package io.github.jediming.wecombot.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RedactorTest {
    @ParameterizedTest
    @ValueSource(strings = {"13800138000", "4111 1111 1111 1111", "4111  1111  1111  1111", "138.0013.8000",
            "138—0013—8000", "090-1234-5678", "(090)1234-5678", "１３８００１３８０００", "11010519491231002X",
            "EE1234567", "TR1234567", "A123456(7)", "A123456（7）", "20261225123456"})
    void A11_masksNumbers(String number) {
        String masked = Redactor.mask("号码是" + number + "，谢谢");
        assertEquals("号码是[号码]，谢谢", masked.replace("([号码]", "[号码]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"2026-12-25 10:30 付了 1234567 元", "2026.12.25", "2026/1/5", "共 1234567.89 元", "合计 219035271.7400", "-1219035271.74",
            "航班 NH1234 有 3 位乘客", ""})
    void keepsDatesAmountsAndFlights(String text) {
        assertEquals(text, Redactor.mask(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"token 过期怎么办", "密码是多少", "\"Key\": \"PRI\", \"Default\": null", "\"Key\": \"\"", "token expired",
            "航线 HKG/NRT", "\"passenger_id\": 5", "\"card_name\": \"公司卡\"", "https://a.cn/x?y=1"})
    void C9_keepsOrdinaryTextAndIndexInfo(String text) {
        assertEquals(text, Redactor.stripSecrets(text));
    }

    @ParameterizedTest
    @ValueSource(strings = {"密码：hunter", "密码是hunter2", "password abc12345", "api_key\": \"xyz\"", "key=abc", "Authorization: Bearer abc",
            "passengerName=ZHANG SAN", "lastName\\\": \\\"ZHANG\\\"", "ZHANG/SAN MR", "LI/XIAO MING MRS", "Password>abc", "Bearer eyJhbGciOiJIUzI1NiJ9"})
    void C9_removesSecrets(String text) {
        assertEquals("[已删除]", Redactor.stripSecrets(text));
    }

    @Test
    void A11_masksNumberAfterDateAndEmail() {
        assertEquals("2026-12-25 [号码] [邮箱]", Redactor.mask("2026-12-25 13800138000 a.b@example.com"));
        assertEquals("", Redactor.mask(null));
    }
}
