# 日志排障方法
按单号、请求 ID 或 traceId 查日志与统计错误分布的方法；日志来源名称由部署方在 LOG_SOURCES 中配置。

## 基本步骤
1. 先在工具定义的 `source` 枚举里选择正确的日志来源别名（别名在 `LOG_SOURCES` 中配置为 `别名=project/logstore`）。
2. 用精确标识（订单号、请求 ID、traceId）配合 `ERROR` 或时间窗口搜索，把 `minutes` 控制在 30–120 分钟内。
3. 需要短语精确匹配时用双引号包住短语；不要用容器名或未建索引的字段过滤，只有建了索引的字段（通常是正文 `content`）能写进查询条件。

## SLS 常用写法示例
```
ERROR and timeout
ERROR | SELECT count(*) AS total
* | SELECT approx_distinct(traceId) AS uv LIMIT 10
```

统计结果只代表所选日志来源和时间窗口内的日志条数，需与数据库业务记录交叉核对后再下结论。
