package io.github.jediming.wecombot.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.jediming.wecombot.llm.Redactor;
import io.github.jediming.wecombot.store.ChatStore;
import io.github.jediming.wecombot.store.ChatStore.Conversation;
import io.github.jediming.wecombot.store.ChatStore.Meeting;
import io.github.jediming.wecombot.store.ChatStore.Message;

import java.io.IOException;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.*;
import java.util.concurrent.Future;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

public final class MeetingWorkflow {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter INPUT = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss");
    private static final Pattern CONFIRM = Pattern.compile("(?iuU)\\s*(确认|确认创建|创建|确定|好的|可以|没问题|ok)[\\s。！!?.？,，、；;…]*");
    private static final String UNKNOWN = "创建会议的结果不确定，请先在企业微信日历里核对，不要重复创建。";
    private final ChatStore store;
    private final Clock clock;
    private final WecomCli cli;

    public MeetingWorkflow(ChatStore store, Clock clock, WecomCli cli) {
        this.store = store;
        this.clock = clock;
        this.cli = cli;
    }

    public static final class Reply {
        public final Long meetingId;
        public final String text;
        public final boolean replay;

        Reply(Long meetingId, String text) {
            this(meetingId, text, false);
        }

        Reply(Long meetingId, String text, boolean replay) {
            this.replay = replay;
            this.meetingId = meetingId;
            this.text = text;
        }
    }

    public static final class Invalid extends Exception {
        Invalid(String message) { super(message); }
    }

    public Reply plan(Conversation c, String sender, JsonNode args, Long previous, LongSupplier remaining) throws Invalid {
        String subject = args.path("subject").asText().trim();
        String location = args.path("location").asText().trim();
        String description = args.path("description").asText().trim();
        int minutes = args.path("minutes").asInt(60);
        if (subject.isEmpty() || subject.getBytes(UTF_8).length > 255 || subject.matches("(?s).*[\\r\\n].*"))
            throw new Invalid("主题须为一行，最多 255 字节。");
        if (location.getBytes(UTF_8).length > 128) throw new Invalid("地点最多 128 字节。");
        if (description.codePointCount(0, description.length()) > 500) throw new Invalid("备注最多 500 字。");
        if (minutes < 1 || minutes > 1440) throw new Invalid("时长须为 1 至 1440 分钟。");
        LocalDateTime begin;
        try {
            begin = LocalDateTime.parse(args.path("begin").asText(), INPUT);
        } catch (DateTimeException invalid) {
            throw new Invalid("开始时间须为有效当地时间 yyyy-MM-dd HH:mm。");
        }
        if (!begin.isAfter(LocalDateTime.now(clock))) throw new Invalid("开始时间已过，请换个时间。");
        LocalDateTime end = begin.plusMinutes(minutes);
        Map<String, String> people = new LinkedHashMap<>();
        people.put(sender, "本人");
        String attendees = args.path("attendees").asText().trim();
        if (!"仅自己".equals(attendees)) resolve(attendees, people);
        ObjectNode payload = JSON.createObjectNode().put("subject", subject)
                .put("begin_time", begin.format(TIME)).put("end_time", end.format(TIME));
        payload.putObject("timezone").put("timezone_id", clock.getZone().getId());
        ArrayNode ids = payload.putArray("attendees");
        people.keySet().forEach(id -> ids.addObject().put("userid", id));
        if (!location.isEmpty()) payload.put("location", location);
        if (!description.isEmpty()) payload.put("description", description);
        String room = args.path("room").asText().trim();
        String building = args.path("building").asText().trim();
        String roomLine = "", warning;
        try (WecomCli.Queries queries = cli.new Queries(remaining)) {
            ObjectNode free = JSON.createObjectNode().put("begin_time", begin.format(TIME)).put("end_time", end.format(TIME))
                    .put("min_duration_minutes", minutes).put("limit", 10);
            free.set("userids", ids);
            Future<JsonNode> availability = queries.submit("calendar schedules free list", free);
            if (!"不需要".equals(room) && (!room.isEmpty() || people.size() > 1)) {
                String previousPayload = building.isEmpty() ? store.lastCreatedMeetingPayload(c.id) : null;
                roomLine = MeetingRooms.select(queries, payload, room, building, previousPayload);
            }
            warning = availability(queries.await(availability).path("slots"), payload, people, sender);
        }
        String finish = end.toLocalDate().equals(begin.toLocalDate()) ? end.format(DateTimeFormatter.ofPattern("HH:mm")) : end.format(INPUT);
        String card = "**待确认的会议**\n主题：" + subject + "\n时间：" + begin.format(INPUT) + " – " + finish
                + "（周" + "一二三四五六日".charAt(begin.getDayOfWeek().getValue() - 1) + "）"
                + "\n参会人：" + String.join("、", people.values()) + roomLine
                + (location.isEmpty() ? "" : "\n地点：" + location)
                + (description.isEmpty() ? "" : "\n备注：" + description)
                + (warning.isEmpty() ? "" : "\n⚠️ " + warning)
                + "\n\n回复“确认”创建会议；要修改请直接说。";
        if (card.getBytes(UTF_8).length > 20478) throw new Invalid("确认卡过长，请缩短内容。");
        return new Reply(store.draftMeeting(c, previous, payload.toString(), card, clock), card);
    }

    private void resolve(String attendees, Map<String, String> people) throws Invalid {
        String[] items = attendees.split("[、,，]", -1);
        if (items.length > 50) throw new Invalid("参会人最多 50 人。");
        for (int from = 0; from < items.length; from += 10) {
            List<String[]> names = new ArrayList<>();
            ObjectNode request = JSON.createObjectNode();
            ArrayNode keywords = request.putArray("keywords");
            for (int i = from; i < Math.min(from + 10, items.length); i++) {
                String[] parts = items[i].trim().split("\\|", -1);
                if (parts.length > 2 || parts[0].trim().isEmpty() || parts[parts.length-1].trim().isEmpty())
                    throw new Invalid("请填写参会人姓名，重名时写“姓名|部门或职务关键词”。");
                keywords.add(parts[0].trim());
                names.add(parts);
            }
            JsonNode users;
            try {
                users = cli.run("contact users search", request).path("users");
                if (!users.isArray()) throw new IOException();
            } catch (IOException failure) {
                throw new Invalid("通讯录查询失败，请稍后再试。");
            }
            for (String[] parts : names) {
                JsonNode user = choose(users, parts[0].trim(), parts.length == 1 ? "" : parts[1].trim(), names.size() == 1);
                people.put(user.get("userid").asText(), name(user));
            }
        }
        if (people.size() > 50) throw new Invalid("含提问人最多 50 人。");
    }

    private static String name(JsonNode user) {
        return user.path("name").asText().replaceFirst("\\s*[(（][^()（）]*[)）]\\s*$", "").trim();
    }

    private static boolean contains(String value, String part) {
        return value.toLowerCase(Locale.ROOT).contains(part.toLowerCase(Locale.ROOT));
    }

    private static JsonNode choose(JsonNode users, String key, String filter, boolean single) throws Invalid {
        Map<String, JsonNode> exact = new LinkedHashMap<>(), candidates = new LinkedHashMap<>();
        for (JsonNode user : users) {
            String id = user.path("userid").asText();
            if (id.isEmpty() || name(user).isEmpty()) continue;
            boolean match = key.equalsIgnoreCase(user.path("name").asText()) || key.equalsIgnoreCase(name(user))
                    || key.equalsIgnoreCase(user.path("alias").asText());
            if (match) exact.put(id, user);
            if (single || match) candidates.put(id, user);
            for (JsonNode keyword : user.path("matched_keywords"))
                if (key.equalsIgnoreCase(keyword.asText())) candidates.put(id, user);
        }
        Map<String, JsonNode> pool = exact.isEmpty() ? candidates : exact;
        List<JsonNode> matches = new ArrayList<>();
        for (JsonNode user : pool.values()) {
            boolean accept = contains(user.path("position").asText(), filter) || contains(user.path("alias").asText(), filter);
            for (JsonNode dept : user.path("departments")) accept |= contains(dept.asText(), filter);
            if (accept) matches.add(user);
        }
        if (matches.isEmpty()) throw new Invalid("未找到参会人“" + key + "”，请核对姓名或部门。");
        if (matches.size() == 1 && (!exact.isEmpty() || candidates.size() == 1)) return matches.get(0);
        StringJoiner options = new StringJoiner("、");
        for (JsonNode user : matches.subList(0, Math.min(5, matches.size()))) {
            String dept = user.path("departments").path(0).asText();
            options.add(name(user) + "（" + dept.substring(dept.lastIndexOf('/') + 1) + " " + user.path("position").asText() + "）");
        }
        throw new Invalid("请让对方选择“" + key + "”：" + options + "，再用“姓名|部门或职务关键词”。");
    }

    private String availability(JsonNode slots, ObjectNode payload, Map<String, String> people, String sender) {
        String begin = payload.get("begin_time").asText(), end = payload.get("end_time").asText();
        if (!slots.isArray()) return "忙闲没有查到";
        for (JsonNode slot : slots) {
            for (String field : Arrays.asList("available_users", "busy_users")) {
                for (JsonNode user : slot.path(field))
                    if (sender.equals(user.path("userid").asText()) && !name(user).isEmpty()) people.put(sender, name(user));
            }
            if (slot.path("begin_time").asText().compareTo(begin) > 0 || slot.path("end_time").asText().compareTo(end) < 0)
                continue;
            if (!slot.path("available_users").isArray()) return "忙闲没有查到";
            Map<String, String> busy = new LinkedHashMap<>(people);
            for (JsonNode user : slot.get("available_users")) busy.remove(user.path("userid").asText());
            return busy.isEmpty() ? "" : String.join("、", busy.values()) + "这段时间已有安排";
        }
        return "有参会人这段时间已有安排";
    }

    private static boolean accepts(Message message, String card) {
        if (message.reqId == null || !"text".equals(message.type) || message.text == null) return false;
        String[] parts = message.text.split("\n\\[引用]", 2);
        if (!CONFIRM.matcher(parts[0]).matches()) return false;
        if (parts.length == 1) return true;
        String[] lines = card.split("\n", 4);
        List<String> quoted = Arrays.asList(parts[1].trim().split("\\r?\\n"));
        return quoted.contains(lines[1]) && quoted.contains(lines[2]);
    }

    public Reply confirm(Conversation c, List<Message> batch) {
        Message first = batch.get(0);
        if (first.reqId == null || first.text == null || !CONFIRM.matcher(first.text.split("\n\\[引用]", 2)[0]).matches()) return null;
        long confirmId = first.id;
        Meeting prior = store.meeting(c.id, confirmId);
        if (prior != null) {
            if (!store.current(c) || clock.millis() >= c.lease) return null;
            if ("RUNNING".equals(prior.status)) {
                store.finishMeeting(prior.id, confirmId, "UNKNOWN", UNKNOWN, clock.millis());
                return new Reply(null, UNKNOWN, true);
            }
            return new Reply("WAITING".equals(prior.status) ? prior.id : null, prior.result, true);
        }
        Meeting draft = store.meeting(c.id, null);
        if (draft == null || !"WAITING".equals(draft.status) || draft.replyId == 0
                || !batch.stream().allMatch(m -> accepts(m, draft.card))) return null;
        if (!store.startMeeting(c, draft, confirmId, clock)) return null;
        try {
            ObjectNode payload = (ObjectNode) JSON.readTree(draft.payload);
            payload.remove("_building");
            LocalDateTime begin = LocalDateTime.parse(payload.get("begin_time").asText(), TIME);
            if (!begin.isAfter(LocalDateTime.now(clock)))
                return finish(draft, confirmId, "FAILED", "开始时间已过，没有创建会议，请重新选择时间。");
            JsonNode response = cli.run("meeting create", payload,
                    () -> store.current(c) && clock.millis() < c.lease && begin.isAfter(LocalDateTime.now(clock)));
            if (response == null)
                return finish(draft, confirmId, "FAILED", "会话已变化或开始时间已过，没有创建会议。");
            int code = WecomCli.code(response);
            String help = response.path("help_message").asText("").trim();
            String roomId = payload.path("meeting_room_id").asText("");
            if (!roomId.isEmpty()) help = help.replace(roomId, "[已删除]");
            if (code >= 893000 && code <= 893999) return finish(draft, confirmId, "UNKNOWN", UNKNOWN);
            if (code == 850003 || code == 851008 || !help.isEmpty())
                return finish(draft, confirmId, "WAITING", "会议没有创建，请先完成授权。\n" + help + "\n授权后回复“确认”即可重试。");
            if (code != WecomCli.NO_CODE && code != 0) {
                String reason = Redactor.maskBot(response.path("errmsg").asText(""));
                // 服务端可能在错误说明里回显请求中的 userid，回复也会进入后续模型历史。
                for (JsonNode attendee : payload.path("attendees")) {
                    if (reason.contains(attendee.path("userid").asText())) reason = "";
                }
                if (!roomId.isEmpty() && reason.contains(roomId)) reason = "";
                if (reason.isEmpty() || reason.length() > 200) reason = "企业微信错误码 " + code;
                return finish(draft, confirmId, "FAILED", "会议没有创建。" + reason
                        + (roomId.isEmpty() ? "" : "。请换一间会议室或换个时间。"));
            }
            if (response.has("error")) {
                String error = response.at("/error/code").asText();
                if ("UNKNOWN_COMMAND".equals(error) || "INVALID_JSON_ARGUMENT".equals(error) || "UNKNOWN_OPTION".equals(error))
                    return finish(draft, confirmId, "FAILED", "会议没有创建，命令或参数格式错误。");
            } else if (!response.path("meeting_id").asText("").trim().isEmpty()) {
                String[] lines = draft.card.split("\n", 6);
                String result = "会议已创建。\n" + lines[1] + "\n" + lines[2] + "\n" + lines[3]
                        + (roomId.isEmpty() ? "" : "\n" + lines[4])
                        + "\n会议号：" + response.path("meeting_code").asText("请查看日历")
                        + "\n入会链接：" + response.path("meeting_link").asText("请查看日历");
                return finish(draft, confirmId, "DONE", result);
            }
        } catch (IOException | DateTimeException uncertain) {
            // 请求可能已经生效，不能重试。
        }
        return finish(draft, confirmId, "UNKNOWN", UNKNOWN);
    }

    private Reply finish(Meeting draft, long confirmId, String status, String text) {
        store.finishMeeting(draft.id, confirmId, status, text, clock.millis());
        return new Reply("WAITING".equals(status) ? draft.id : null, text);
    }
}
