# 订单与退款示例（虚构）
订单、支付、退款类问题的示例口径与 SQL；表名和字段全部是虚构演示，接入时请替换为自己的库表。

> 以下表结构为虚构示例（`demo_erp` 库），用来演示“口径 + 索引 + 可复用 SQL”的写法。部署时请按你的真实业务替换。

## 示例表
- `orders`（订单主表）：`id` 主键，`order_no` 业务单号（唯一索引），`user_id` 客户 ID（普通索引），`status` 状态（0 待支付 / 1 已支付 / 2 已发货 / 3 已完成 / 4 已关闭），`amount` 订单金额，`currency` 币种，`create_time` 创建时间（索引）。
- `payments`（支付流水）：`id` 主键，`order_no`（索引），`channel` 支付渠道，`pay_amount` 实付金额，`pay_time` 支付时间，`status`（1 成功 / 2 退款中 / 3 已退款）。
- `refunds`（退款单）：`id` 主键，`refund_no` 退款单号（唯一索引），`order_no`（索引），`refund_amount` 退款金额，`status`（0 申请中 / 1 退款成功 / 2 退款失败），`create_time`（索引）。

## 示例 SQL
查某单当前状态与实付金额：
```sql
SELECT o.order_no, o.status, o.amount, o.currency, p.pay_amount, p.pay_time
FROM orders o LEFT JOIN payments p ON p.order_no = o.order_no
WHERE o.order_no = 'DEMO-1001' LIMIT 20
```

按天统计已支付订单数和实付总额（注意时间范围与币种口径）：
```sql
SELECT DATE(create_time) AS d, COUNT(*) AS cnt, SUM(amount) AS total
FROM orders
WHERE status IN (1, 2, 3) AND create_time >= '2026-12-20 00:00:00' AND create_time < '2026-12-27 00:00:00'
GROUP BY DATE(create_time) ORDER BY d LIMIT 20
```

查询不到时依次核对：单号是否属于另一个逻辑库（如 `finance`）、时间条件是否漏掉了边界、状态过滤是否排除了已关闭订单。
