package io.github.jediming.wecombot.demo;

import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/** 只在 demo profile 下写入虚构演示数据，让后台统计、会话和 FAQ 页面可以直接查看。 */
@Component
@Profile("demo")
public class DemoDataInitializer implements ApplicationRunner {
    private final JdbcTemplate sql;
    private final Clock clock;

    public DemoDataInitializer(JdbcTemplate sql, Clock clock) {
        this.sql = sql;
        this.clock = clock;
    }

    private static final String[][] QA = {
        {"订单 DEMO-1001 的退款到账了吗？", "已退款。退款金额 CNY 199.00 已于昨天 15:42 原路退回，商户侧状态为退款成功。"},
        {"帮我看下 DEMO-1002 为什么还在待支付", "订单 DEMO-1002 尚未收到支付回调，创建于今天 09:18，将在创建 30 分钟后自动关闭。"},
        {"DEMO-1003 的优惠券用了多少？", "订单 DEMO-1003 使用优惠券抵扣 CNY 30.00，实付 CNY 169.00，币种 CNY。"},
        {"查一下这周有多少笔退款单", "本周截至今天共有 47 笔退款申请，其中 41 笔已退款成功、6 笔处理中（按退款申请时间统计）。"},
        {"DEMO-1004 的发票开好了吗", "发票已开具，电子发票号码 DEMO-INV-0091，可在订单详情页下载。"},
        {"DEMO-1005 物流卡住了吗", "物流最后更新时间为今天 08:20，状态为派送中，暂未发现异常停滞。"},
        {"订单 DEMO-1006 能不能部分退款", "该订单包含 3 件商品，支持按单品申请部分退款；已发货商品需先完成退货入库。"},
        {"DEMO-1007 的支付渠道是什么", "订单 DEMO-1007 使用企业微信支付，实付 CNY 520.00，支付时间 10:05。"},
        {"最近接口报错多不多", "演示日志中过去一小时 ERROR 共 12 条，集中在库存查询超时，未发现支付回调异常。"},
        {"DEMO-1008 的收货地址能改吗", "订单 DEMO-1008 尚未出库，可以在后台修改收货地址；出库后需联系物流拦截。"},
        {"DEMO-1009 用了哪种配送方式", "订单 DEMO-1009 选择了顺丰包邮配送，包裹重量 1.2kg，预计明天送达。"},
        {"上个月客单价大概多少", "示例统计：上月已完成订单 3,420 笔，实付总额 CNY 486,900.00，平均客单价 CNY 142.40。"},
        {"DEMO-1010 取消后库存退回了吗", "订单 DEMO-1010 已于 11:32 取消成功，占用库存已同步释放回可用库存。"},
        {"批量导入订单的模板在哪里下载", "请在管理后台的「订单导入」页面右上角下载标准 Excel 模板，支持 UTF-8 编码的 CSV 导入。"},
        {"DEMO-1011 的会员积分加上了吗", "该订单实付 CNY 268.00，已按 1 元 1 分规则入账 268 积分，可在会员账户明细查看。"},
        {"为什么有些同事问订单会被拒绝", "数据查询工具只对 BOT_ALLOWED_USERS 白名单内的成员开放，其他成员仅开放 FAQ 问答。"},
        {"DEMO-1012 退款到账银行卡是哪张", "退款原路退回到付款时使用的储蓄卡（尾号已脱敏为 [号码1] 占位保护），预计 1–3 个工作日到账。"},
        {"本周新注册用户趋势怎么样", "演示数据：本周前 6 天累计新增注册用户 1,860 人，较上周同期增长 8.4%，周六为峰值。"},
        {"DEMO-1013 支持开发票吗", "支持电子普通发票，订单完成后可在订单详情页填写抬头申请，通常在 24 小时内开具。"}
    };

    private static final String[][] FAQS = {
        {"如何开通数据查询权限？", "数据查询仅对白名单用户开放。请联系管理员把你的企业微信 userid 加入 BOT_ALLOWED_USERS。"},
        {"机器人能直接修改订单数据吗？", "不能。数据库工具只执行只读 SELECT，机器人不会修改业务数据。"},
        {"如何约会议？", "直接发送主题、开始时间和参会人，例如“明天下午3点和张三开需求评审，1小时”。机器人会发送确认卡，回复“确认”后才创建。"},
        {"为什么问到敏感信息时只显示占位符？", "手机号、邮箱、卡号、密钥等会在发给模型前替换为占位符，最终回复在本地还原，避免明文进入模型上下文。"}
    };

    @Override public void run(org.springframework.boot.ApplicationArguments args) {
        Integer existing = sql.queryForObject("select count(*) from kf_message", Integer.class);
        if (existing != null && existing > 0) return;

        List<Long> convIds = new ArrayList<>();
        for (int i = 1; i <= 12; i++) {
            String user = String.format("demo-user-%03d", i);
            sql.update("insert into kf_conversation(open_kfid,external_userid) values(?,?)", "demo-kf", user);
            convIds.add(sql.queryForObject("select id from kf_conversation where open_kfid=? and external_userid=?",
                    Long.class, "demo-kf", user));
        }

        ZoneId zone = clock.getZone();
        long now = clock.millis();
        int[] dailyCounts = {16, 24, 21, 32, 28, 40, 18};
        int seq = 0;
        for (int day = 0; day < 7; day++) {
            LocalDate date = LocalDate.now(clock).minusDays(6 - day);
            long dayStart = date.atStartOfDay(zone).toInstant().toEpochMilli();
            long span = Math.max(3600000L, Math.min(14 * 3600000L, now - dayStart - 3600000L));
            int count = dailyCounts[day];
            for (int j = 0; j < count; j++) {
                long cid = convIds.get((day * 3 + j) % convIds.size());
                String[] qa = QA[(day * 5 + j) % QA.length];
                long t = dayStart + (long) ((j + 0.5) * span / count);
                if (t > now - 60000) t = now - 60000 - (count - j) * 60000L;
                int inTokens = 600 + (j * 37 + day * 53) % 900;
                int outTokens = 220 + (j * 29 + day * 41) % 500;

                seq++;
                sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,content,status,tokens,send_time,created_at)"
                                + " values(?,?,?,?,?,?,?,?,?)",
                        "demo-c-" + seq, cid, "CUSTOMER", "text", qa[0], "DONE", 0, t, t);
                boolean fail = (j == 3 && day % 2 == 1);
                sql.update("insert into kf_message(msgid,conversation_id,role,msgtype,content,answer_text,status,tokens,send_time,created_at,error)"
                                + " values(?,?,?,?,?,?,?,?,?,?,?)",
                        "demo-b-" + seq, cid, "BOT", "text", qa[1], qa[1], fail ? "FAILED" : "SENT",
                        fail ? 0 : outTokens, t + 4200, t + 4200, fail ? "RETRY_LIMIT" : null);

                sql.update("insert into kf_model_call(conversation_id,created_at,tokens) values(?,?,?)",
                        cid, t + 3000, inTokens + outTokens);
                String tool = j % 5 == 0 ? "search_logs" : (j % 3 == 0 ? "read_handbook" : "query_database");
                String argsJson = "query_database".equals(tool) ? "{\"database\":\"erp\",\"sql\":\"select ... where order_no='DEMO-...'\"}"
                        : ("search_logs".equals(tool) ? "{\"source\":\"demo-app\",\"minutes\":60}" : "{\"chapter\":\"01-order-demo.md\"}");
                sql.update("insert into kf_tool_call(conversation_id,tool_name,masked_args,duration_ms,success,created_at)"
                                + " values(?,?,?,?,?,?)",
                        cid, tool, argsJson, 180 + (j * 31) % 700, j % 11 == 0 ? 0 : 1, t + 1500);
            }
        }

        for (String[] f : FAQS) {
            sql.update("insert into kb_faq(question,answer,enabled) values(?,?,1)", f[0], f[1]);
        }
    }
}
