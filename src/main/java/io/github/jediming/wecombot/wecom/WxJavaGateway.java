package io.github.jediming.wecombot.wecom;

import me.chanjar.weixin.common.error.WxError;
import me.chanjar.weixin.common.error.WxErrorException;
import me.chanjar.weixin.cp.api.WxCpKfService;
import me.chanjar.weixin.cp.bean.WxCpBaseResp;
import me.chanjar.weixin.cp.bean.kf.WxCpKfMsgListResp;
import me.chanjar.weixin.cp.bean.kf.WxCpKfMsgListResp.WxCpKfMsgItem;
import me.chanjar.weixin.cp.bean.kf.WxCpKfMsgSendRequest;
import me.chanjar.weixin.cp.bean.kf.msg.WxCpKfEventMsg;
import me.chanjar.weixin.cp.bean.kf.msg.WxCpKfTextMsg;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

@Component
@Conditional(WecomConfiguration.Kf.class)
public class WxJavaGateway implements WecomGateway {
    private final WxCpKfService kf;

    public WxJavaGateway(WxCpKfService kf) {
        this.kf = kf;
    }

    @Override
    public Page sync(String account, String cursor, String token) {
        WxCpKfMsgListResp page = call(() -> kf.syncMsg(cursor, token, 1000, null, account));
        List<Incoming> messages = new ArrayList<>();
        if (page.getMsgList() != null) {
            for (WxCpKfMsgItem item : page.getMsgList()) {
                Incoming m = incoming(account, item);
                if (m != null) messages.add(m);
            }
        }
        if (page.getHasMore() == null) throw new IllegalStateException();
        return new Page(page.getNextCursor(), page.getHasMore() != 0, messages);
    }

    private static Incoming incoming(String account, WxCpKfMsgItem item) {
        long time = item.getSendTime() == null ? 0 : item.getSendTime() * 1000L;
        WxCpKfEventMsg event = item.getEvent();
        String source = event == null ? item.getOpenKfid() : event.getOpenKfid();
        if (source != null && !account.equals(source)) throw new IllegalStateException();
        if (event != null) {
            String type = event.getEventType();
            if ("msg_send_fail".equals(type)) {
                return new Incoming(event.getFailMsgId(), event.getExternalUserId(), "BOT", type,
                        null, time, event.getFailType());
            }
            if ("user_recall_msg".equals(type) || "servicer_recall_msg".equals(type)) {
                return new Incoming(event.getRecallMsgId(), event.getExternalUserId(),
                        "user_recall_msg".equals(type) ? "CUSTOMER" : "HUMAN", "recall", null, time, null);
            }
            return null;
        }
        boolean customer = Integer.valueOf(3).equals(item.getOrigin());
        if (!customer && !Integer.valueOf(5).equals(item.getOrigin())) return null;
        return new Incoming(item.getMsgId(), item.getExternalUserId(), customer ? "CUSTOMER" : "HUMAN",
                item.getMsgType(), item.getText() == null ? null : item.getText().getContent(), time, null);
    }

    @Override
    public int state(String account, String user) {
        return call(() -> kf.getServiceState(account, user)).getServiceState();
    }

    @Override
    public String transfer(String account, String user, int target) {
        return call(() -> kf.transServiceState(account, user, target, null)).getMsgCode();
    }

    @Override
    public void send(String account, String user, String id, String text) {
        WxCpKfMsgSendRequest request = request(id, text);
        request.setOpenKfid(account);
        request.setToUser(user);
        call(() -> kf.sendMsg(request));
    }

    @Override
    public void sendOnEvent(String code, String id, String text) {
        WxCpKfMsgSendRequest request = request(id, text);
        request.setCode(code);
        call(() -> kf.sendMsgOnEvent(request));
    }

    private static WxCpKfMsgSendRequest request(String id, String text) {
        WxCpKfMsgSendRequest request = new WxCpKfMsgSendRequest();
        request.setMsgId(id);
        request.setMsgType("text");
        WxCpKfTextMsg body = new WxCpKfTextMsg();
        body.setContent(text);
        request.setText(body);
        return request;
    }

    private interface Request<T> {
        T execute() throws WxErrorException;
    }

    private static <T extends WxCpBaseResp> T call(Request<T> request) {
        try {
            T result = request.execute();
            if (result == null || result.getErrcode() == null) throw new IllegalStateException();
            if (!result.success()) throw rejection(result.getErrcode(), result.getErrmsg());
            return result;
        } catch (WxErrorException ex) {
            WxError e = ex.getError();
            // WxJava 4.8.0 的字符串和 Throwable 构造器使用 -99 表示本地异常。
            if (e == null || e.getErrorCode() == -99) throw new IllegalStateException();
            throw rejection(e.getErrorCode(), e.getErrorMsg() + " " + e.getErrorMsgEn());
        }
    }

    // 当前 SDK 枚举没有客服 msgid 重复的专属码，仅识别明确的提示。
    private static final Pattern DUPLICATE = Pattern.compile(
            "(?i)(?:duplicate[d]?|repeat(?:ed)?|重复)\\s*msg_?id|msg_?id\\s*(?:is\\s+)?(?:duplicate[d]?|repeat(?:ed)?|already exists?|重复|已存在)");

    private static Rejected rejection(long code, String message) {
        return new Rejected(code, message != null && DUPLICATE.matcher(message).find());
    }
}
