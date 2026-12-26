package io.github.jediming.wecombot.wecom;

import com.google.gson.JsonObject;
import me.chanjar.weixin.common.enums.WxType;
import me.chanjar.weixin.common.util.http.RequestExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import me.chanjar.weixin.common.error.WxError;
import me.chanjar.weixin.common.error.WxErrorException;
import me.chanjar.weixin.cp.api.WxCpService;
import me.chanjar.weixin.cp.api.impl.WxCpKfServiceImpl;
import me.chanjar.weixin.cp.config.impl.WxCpDefaultConfigImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WxJavaGatewayTest {
    private final WxCpService cp = mock(WxCpService.class);
    private final WecomGateway gateway = new WxJavaGateway(new WxCpKfServiceImpl(cp));

    @BeforeEach void configure() {
        when(cp.getWxCpConfigStorage()).thenReturn(new WxCpDefaultConfigImpl());
    }

    @Test void A12_syncMapsWireFieldsAndEventTargets() throws Exception {
        when(cp.post(endsWith("/sync_msg"), any(JsonObject.class))).thenReturn(
                "{errcode:0,has_more:1,next_cursor:'next',msg_list:[" +
                "{msgid:'a',open_kfid:'kf',external_userid:'u',send_time:123,origin:3,msgtype:'text',text:{content:'问'}}," +
                "{msgid:'b',external_userid:'u',send_time:124,origin:5,msgtype:'voice'}," +
                "{msgtype:'event',event:{event_type:'user_recall_msg',external_userid:'u',recall_msgid:'a'}}," +
                "{msgtype:'event',event:{event_type:'servicer_recall_msg',external_userid:'u',recall_msgid:'b'}}," +
                "{msgtype:'event',event:{event_type:'msg_send_fail',external_userid:'u',fail_msgid:'z',fail_type:10}}," +
                "{msgtype:'event',event:{event_type:'enter_session'}}]}");
        WecomGateway.Page page = gateway.sync("kf", "c", "ticket");
        verify(cp).post(endsWith("/sync_msg"), argThat((JsonObject j) -> j.get("cursor").getAsString().equals("c")
                && j.get("open_kfid").getAsString().equals("kf") && j.get("token").getAsString().equals("ticket")));
        assertThat(page.more).isTrue();
        assertThat(page.cursor).isEqualTo("next");
        assertThat(page.messages).extracting(m -> m.id).containsExactly("a", "b", "a", "b", "z");
        assertThat(page.messages).extracting(m -> m.role).containsExactly("CUSTOMER", "HUMAN", "CUSTOMER", "HUMAN", "BOT");
        assertThat(page.messages).extracting(m -> m.type).containsExactly("text", "voice", "recall", "recall", "msg_send_fail");
        assertThat(page.messages.get(0).time).isEqualTo(123000);
        assertThat(page.messages.get(0).text).isEqualTo("问");
        assertThat(page.messages.get(4).failType).isEqualTo(10);
    }

    @Test void A7_stateAndBothSendFormats() throws Exception {
        when(cp.post(endsWith("/service_state/get"), anyString())).thenReturn("{errcode:0,service_state:1}");
        when(cp.post(endsWith("/service_state/trans"), anyString())).thenReturn("{errcode:0,msg_code:'code1'}");
        when(cp.post(endsWith("/send_msg"), anyString())).thenReturn("{errcode:0}");
        when(cp.post(endsWith("/send_msg_on_event"), anyString())).thenReturn("{errcode:0}");
        assertThat(gateway.state("kf", "u")).isEqualTo(1);
        assertThat(gateway.transfer("kf", "u", 2)).isEqualTo("code1");
        verify(cp).post(endsWith("/service_state/trans"), contains("\"service_state\":2"));
        gateway.send("kf", "u", "msg1", "你好");
        gateway.sendOnEvent("code1", "msg2", "提示");
        verify(cp).post(endsWith("/send_msg"), argThat((String s) -> s.contains("\"touser\":\"u\"")
                && s.contains("\"open_kfid\":\"kf\"") && s.contains("\"msgid\":\"msg1\"") && s.contains("你好")));
        verify(cp).post(endsWith("/send_msg_on_event"), argThat((String s) -> s.contains("\"code\":\"code1\"")
                && s.contains("\"msgid\":\"msg2\"") && !s.contains("touser") && s.contains("提示")));
    }

    @Test void A4_explicitRejectionDuplicateAndTransportAreDistinct() throws Exception {
        when(cp.post(endsWith("/send_msg"), anyString())).thenReturn("{errcode:123,errmsg:'bad request'}")
                .thenThrow(new WxErrorException(new WxError(123, "duplicate msgid")))
                .thenThrow(new WxErrorException(new IOException("timeout")));
        assertThatThrownBy(this::send).isInstanceOfSatisfying(WecomGateway.Rejected.class, e -> {
            assertThat(e.code).isEqualTo(123);
            assertThat(e.duplicate).isFalse();
        });
        assertThatThrownBy(this::send).isInstanceOfSatisfying(WecomGateway.Rejected.class, e -> assertThat(e.duplicate).isTrue());
        assertThatThrownBy(this::send).isInstanceOf(RuntimeException.class).isNotInstanceOf(WecomGateway.Rejected.class);
    }

    private void send() { gateway.send("kf", "u", "id", "text"); }
    @Test void A4_sdkKeepsExplicitBusyErrorWithoutInternalRetry() throws Exception {
        WxCpDefaultConfigImpl config = new WxCpDefaultConfigImpl();
        config.setCorpId("test");
        config.updateAccessToken("fake", 7200);
        WxCpService service = (WxCpService) ReflectionTestUtils.getField(
                new WecomConfiguration().kfService(config), "cpService");
        service.setMaxRetryTimes(0);
        @SuppressWarnings("unchecked")
        RequestExecutor<String, String> http = mock(RequestExecutor.class);
        when(http.execute(anyString(), anyString(), eq(WxType.CP)))
                .thenThrow(new WxErrorException(new WxError(-1, "busy")));
        assertThatThrownBy(() -> service.execute(http, "https://example.invalid/send_msg", "{}"))
                .isInstanceOfSatisfying(WxErrorException.class, e -> assertThat(e.getError().getErrorCode()).isEqualTo(-1));
        verify(http, times(1)).execute(anyString(), anyString(), eq(WxType.CP));
    }
}
