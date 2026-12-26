package io.github.jediming.wecombot.workflow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.jediming.wecombot.workflow.MeetingWorkflow.Invalid;

import java.io.IOException;
import java.util.StringJoiner;
import java.util.concurrent.Future;

final class MeetingRooms {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SEARCH = "meeting rooms search";

    static String select(WecomCli.Queries queries, ObjectNode payload, String room, String building,
                         String previous) throws Invalid {
        int count = payload.get("attendees").size();
        boolean automatic = room.isEmpty();
        ObjectNode request = JSON.createObjectNode().put("begin_time", payload.get("begin_time").asText())
                .put("end_time", payload.get("end_time").asText()).put("limit", 100)
                .put("min_capacity", automatic ? count : 1);
        if (!automatic) request.put("room_keyword", room);

        Future<JsonNode> list = queries.submit("meeting rooms buildings list", JSON.createObjectNode());
        JsonNode last = previousBuilding(previous);
        // 未指定楼栋且没有历史时，让企业微信推断常用楼，和楼栋列表并行查。
        Future<JsonNode> inferred = building.isEmpty() && last == null ? queries.submit(SEARCH, request.deepCopy()) : null;
        JsonNode response = queries.await(list);
        JsonNode buildings = response.path("buildings");
        if (WecomCli.code(response) == 400087 || buildings.isArray() && buildings.isEmpty())
            return unavailable(automatic, "没有可访问的楼栋");
        if (!buildings.isArray()) return unavailable(automatic, "楼栋查询失败");

        JsonNode selected = null;
        if (!building.isEmpty()) {
            selected = match(buildings, building);
            if (selected == null) throw choices(buildings);
        } else if (last != null) {
            selected = match(buildings, label(last));
        }
        JsonNode search = null;
        if (selected == null) {
            search = queries.await(inferred == null ? queries.submit(SEARCH, request.deepCopy()) : inferred);
            if (WecomCli.code(search) == 400084) {
                if (buildings.size() != 1) throw choices(buildings);
                selected = buildings.get(0);
                search = null;
            }
        }
        if (search == null) {
            request.put("building_city", selected.path("city").asText()).put("building_name", selected.path("name").asText());
            search = queries.await(queries.submit(SEARCH, request));
        }
        if (WecomCli.code(search) == 400087) return unavailable(automatic, "没有可访问的楼栋");
        if (search.isMissingNode() || search.has("error") || search.path("errcode").asInt() != 0)
            return unavailable(automatic, "会议室查询失败");
        if (selected == null) {
            selected = match(buildings, label(search.path("inferred_building")));
            if (selected == null && buildings.size() == 1) selected = buildings.get(0);
            if (selected == null) throw choices(buildings);
        }
        JsonNode recommendations = search.path("recommendations");
        JsonNode chosen = null;
        if (automatic) {
            if (!recommendations.isArray()) return unavailable(true, "会议室查询失败");
            for (JsonNode candidate : recommendations) {
                int seats = candidate.path("capacity").asInt();
                if (usable(candidate) && seats >= count && (chosen == null || seats < chosen.get("capacity").asInt()))
                    chosen = candidate;
            }
            if (chosen == null) return unavailable(true, "没有够大的空闲会议室");
        } else {
            int matches = 0;
            for (JsonNode target : search.path("target")) {
                JsonNode candidate = target.path("room");
                if (!room.equals(candidate.path("name").asText())) continue;
                matches++;
                if ("bookable".equals(target.path("status").asText()) && usable(candidate)) chosen = candidate;
            }
            if (matches != 1 || chosen == null) {
                StringJoiner options = new StringJoiner("、");
                int shown = 0;
                for (JsonNode candidate : recommendations) {
                    if (!usable(candidate)) continue;
                    options.add(display(candidate));
                    if (++shown == 4) break;
                }
                throw new Invalid("指定会议室不可订、未找到或有重名，请让对方选择其他会议室或换时间。"
                        + (shown == 0 ? "" : "可选：" + options));
            }
        }
        payload.set("meeting_room_id", chosen.get("meeting_room_id"));
        // 楼栋仅供本会话下一次选房时参考，创建前移除。
        payload.putObject("_building").put("name", selected.path("name").asText()).put("city", selected.path("city").asText());
        int seats = chosen.path("capacity").asInt();
        return "\n会议室：" + selected.path("name").asText() + " " + display(chosen)
                + (seats < count ? " ⚠️ 只能坐 " + seats + " 人" : "");
    }

    private static JsonNode previousBuilding(String previous) {
        if (previous == null) return null;
        try { return JSON.readTree(previous).get("_building"); }
        catch (IOException invalid) { return null; }
    }

    private static String label(JsonNode building) {
        return building.path("city").asText() + " " + building.path("name").asText();
    }

    private static JsonNode match(JsonNode buildings, String key) {
        JsonNode found = null;
        for (JsonNode b : buildings) {
            if (!key.equals(b.path("name").asText()) && !key.equals(label(b))) continue;
            if (found != null) return null;
            found = b;
        }
        return found;
    }

    private static Invalid choices(JsonNode buildings) {
        StringJoiner options = new StringJoiner("、");
        for (int i = 0; i < Math.min(10, buildings.size()); i++) options.add(label(buildings.get(i)));
        return new Invalid("请让对方选择楼栋：" + options);
    }

    private static boolean usable(JsonNode room) {
        return !room.path("meeting_room_id").asText("").trim().isEmpty() && !room.path("name").asText("").isEmpty()
                && room.path("capacity").asInt() > 0;
    }

    private static String display(JsonNode room) {
        return (room.path("floor").asText("") + " " + room.path("name").asText()).trim()
                + "（可坐 " + room.path("capacity").asInt() + " 人）";
    }

    private static String unavailable(boolean automatic, String reason) throws Invalid {
        if (!automatic) throw new Invalid(reason + "，无法确认指定会议室，请让对方换一间或选择不需要会议室。");
        return "\n会议室：没有可预订的（" + reason + "），将只创建线上会议";
    }
}
