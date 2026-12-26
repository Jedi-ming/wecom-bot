package io.github.jediming.wecombot.llm;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 发给外部模型前遮蔽邮箱、护照与港澳证件号，以及 8 位以上的数字串（电话、证件号、卡号）；保留日期和带小数的金额。 */
public final class Redactor {
    private static final Pattern EMAIL = Pattern.compile("(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    // \p{Nd} 同时匹配全角数字。keep 必须排在前面，先于号码规则匹配。
    private static final Pattern NUMBER = Pattern.compile("(?<!\\p{Nd})(?:"
            + "(?<keep>(?:19|20)\\p{Nd}{2}([-./])\\p{Nd}{1,2}\\2\\p{Nd}{1,2}(?!\\p{Nd})|\\p{Nd}{1,12}\\.\\p{Nd}{1,8}(?![\\p{Nd}.]))"
            + "|(?<![A-Za-z])[A-Za-z]{1,2}\\p{Nd}{6}(?:\\p{Nd}|[(（][\\p{Nd}Aa][)）])(?!\\p{Nd})"
            + "|\\p{Nd}(?:[\\s._·()（）—–-]{0,3}\\p{Nd}){7,}[Xx]?)");

    private Redactor() {
    }

    public static String mask(String text) {
        if (text == null) {
            return "";
        }
        Matcher m = NUMBER.matcher(EMAIL.matcher(text).replaceAll("[邮箱]"));
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            m.appendReplacement(out, m.group("keep") == null ? "[号码]" : m.group());
        }
        return m.appendTail(out).toString();
    }

    /** 密码密钥、完整卡号、CVV 和旅客身份信息的字段名；SQL 校验与结果脱敏共用。 */
    static final String PRIVATE = "password|passwd|pwd|secret|token|(?:api|access|private|app|sign|encrypt|aes)[_-]?key"
            + "|authorization|credential|密码|口令|密钥|秘钥|令牌|私钥|cvv|cvc|card_?(?:number|num|no)(?![a-z])|passport|id_?card|cert_?(?:no|num|number|code)(?![a-z])"
            + "|birth_?(?:day|date)|(?:first|last|given|sur|family)_?name|passenger[0-9]*_?(?:name|json|mobile|email|card)"
            + "|contacts?_?(?:name|person|phone|mobile|tel|email|address)|(?:pax|psg)_?name|bank_?card|identity_?(?:no|card)";
    private static final String SECRET_NAME = "(?:(?<![\\w.-])[\\w.-]*(?:" + PRIVATE + ")[\\w.-]*"
            // 表结构里的 "Key": "PRI" 是索引信息，要留给模型
            + "|\\bkey(?![\"']?\\s*:\\s*\"(?:PRI|MUL|UNI)?\"))(?:\\\\*[\"'\u0060])?";
    // 有冒号、等号或 XML 标签就删整段值；只隔空格或“是/为”时，值要像密钥才删，避免把“token 过期怎么办”整句删掉。
    private static final Pattern SECRET = Pattern.compile("(?i)" + SECRET_NAME
            + "(?:\\s*[:=：]\\s*(?:\"(?:\\\\.|[^\"\\\\])*+\"?|'(?:\\\\.|[^'\\\\])*+'?|[^,，;；\\r\\n}]+)|>[^<\\r\\n]+"
            + "|\\s*[为是]\\s*[\\x21-\\x7e]{4,}|\\s+(?=[\\x21-\\x7e]*[0-9])[\\x21-\\x7e]{6,})"
            + "|" + SECRET_NAME + "\\s*\\(\\s*(?:[^\\s\"]*\\d+:\\s*)?\"(?:\\\\.|[^\"\\\\])*+\"?"
            // 没有字段名也能认出的密钥和连接串账号
            + "|\\bBearer\\s+[\\w.~+/=-]{16,}|\\bsk-[\\w-]{16,}|\\bLTAI\\w{12,}|(?<=://)[^\\s:/@\"]+:[^\\s/@\"]+(?=@)"
            // 英文拼音姓名，如 ZHANG/SAN MR
            + "|(?-i:\\b[A-Z]{2,30}/(?:[A-Z]{4,30}\\b(?: [A-Z]{2,30}\\b)*|[A-Z]{2,30}(?: [A-Z]{2,30}\\b)+))"
            + "|(?<=乘客|旅客|姓名|乘机人)[^A-Za-z\\r\\n]{0,6}(?-i:[A-Z]{2,30}/[A-Z]{1,30}(?: [A-Z]{1,30}\\b)*)"
            + "|(?-i:\\b[A-Z]{2,30}/[A-Z]{2,30}(?: [A-Z]{2,30})* ?(?:MRS|MR|MS|MSTR|MISS)\\b)");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\[(?:邮箱|号码)[0-9]+\\]");

    public static String stripSecrets(String text) {
        return text == null ? "" : SECRET.matcher(text).replaceAll("[已删除]");
    }

    // 客服渠道继续使用上面的 mask。机器人只隐藏经过类型判断的个人号码。
    private static final String SEP = "[ \\t._·()（）—–-]{0,3}";
    private static final Pattern PERSONAL = Pattern.compile("(?<!\\p{Nd})(?:"
            + "(?<amount>\\p{Nd}{1,12}\\.\\p{Nd}{1,4}(?![.\\p{Nd}]))"
            + "|(?:\\+86" + SEP + ")?[1１]" + SEP + "[3-9３-９](?:" + SEP + "\\p{Nd}){9}"
            + "|(?<id>\\p{Nd}{17}[\\p{Nd}Xx])"
            + "|(?<card>[3-6３-６](?:" + SEP + "\\p{Nd}){14,18})"
            + "|(?<![A-Za-z])[A-Za-z]{1,2}\\p{Nd}{6}(?:\\p{Nd}{1,2}|[(（][\\p{Nd}Aa][)）])"
            + ")(?!\\p{Nd})");

    // 卡号后面隔空格跟着别的数字时，上面的规则会一起吃进去而校验失败，所以先单独找 15、16 位卡号。
    private static final Pattern CARD16 = Pattern.compile(
            "(?<!\\p{Nd})(?<amount>)??(?<id>)??(?<card>[3-6]\\d{15}|[3-6]\\d{3}(?:[ -]\\d{4}){3}|3[47]\\d{13}|3[47]\\d{2}[ -]\\d{6}[ -]\\d{5})(?!\\p{Nd})");

    private static boolean personal(Matcher m) {
        if (m.group("amount") != null) return false;
        String id = m.group("id");
        if (id != null) {
            try {
                java.time.LocalDate.parse(id.substring(6, 14), java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
                return true;
            } catch (java.time.DateTimeException invalid) {
                if ("3456３４５６".indexOf(id.charAt(0)) < 0 || !Character.isDigit(id.charAt(17))) return false;
            }
        } else if (m.group("card") == null) return true;
        String number = m.group();
        int sum = 0;
        boolean twice = false;
        for (int i = m.end() - m.start() - 1; i >= 0; i--) {
            int d = Character.digit(number.charAt(i), 10);
            if (d < 0) continue;
            if (twice && (d *= 2) > 9) d -= 9;
            twice = !twice;
            sum += d;
        }
        return sum % 10 == 0;
    }

    public static String maskBot(String text) {
        return PLACEHOLDER.matcher(new Session().hide(text)).replaceAll("[已遮蔽]");
    }

    /** 与本会话的消息前缀一起过期。并行工具共享同一张占位符表。 */
    public static final class Session {
        private final Map<String, String> names = new HashMap<>();
        private final Map<String, String> originals = new HashMap<>();
        private int emails, numbers;

        public synchronized String hide(String text) {
            return replace(PERSONAL, replace(CARD16, replace(EMAIL, stripSecrets(text))));
        }

        private String replace(Pattern pattern, String text) {
            Matcher m = pattern.matcher(text);
            StringBuffer out = new StringBuffer();
            while (m.find()) {
                if (pattern != EMAIL && !personal(m)) continue;
                String tag = names.get(m.group());
                if (tag == null) {
                    tag = pattern == EMAIL ? "[邮箱" + (++emails) + "]" : "[号码" + (++numbers) + "]";
                    names.put(m.group(), tag);
                    originals.put(tag, m.group());
                }
                m.appendReplacement(out, tag);
            }
            return m.appendTail(out).toString();
        }

        // 引号内允许号码和邮箱，裸值只接受十进制整数。替换后仍须校验整条 SQL。
        synchronized String restoreSql(String text) {
            Matcher matcher = PLACEHOLDER.matcher(text);
            int pos = 0;
            boolean quoted = false;
            while (matcher.find()) {
                while (pos < matcher.start()) {
                    if (text.charAt(pos++) == '\'') quoted = !quoted;
                }
                String value = originals.get(matcher.group());
                if (value == null || value.contains("'") || value.contains("\\")
                        || (!quoted && !value.matches("[0-9]+"))) throw new IllegalArgumentException("占位符无效，非纯数字的占位符须放在单引号内。");
            }
            return restore(text);
        }

        /** 发给用户的回复：手机号、邮箱还原，卡号和证件号只留末四位。 */
        public synchronized String restoreReply(String text) {
            Matcher m = PLACEHOLDER.matcher(text);
            StringBuffer out = new StringBuffer();
            while (m.find()) {
                String value = originals.get(m.group());
                if (value == null) continue;
                String digits = value.replaceAll("[^\\p{Nd}Xx]", "");
                boolean secret = !value.contains("@") && (digits.length() >= 15 || value.matches("[A-Za-z].*"));
                m.appendReplacement(out, Matcher.quoteReplacement(secret ? "****" + digits.substring(Math.max(0, digits.length() - 4)) : value));
            }
            return m.appendTail(out).toString();
        }

        public synchronized String restore(String text) {
            Matcher m = PLACEHOLDER.matcher(text);
            StringBuffer out = new StringBuffer();
            while (m.find()) {
                String value = originals.get(m.group());
                if (value != null) m.appendReplacement(out, Matcher.quoteReplacement(value));
            }
            return m.appendTail(out).toString();
        }
    }
}
