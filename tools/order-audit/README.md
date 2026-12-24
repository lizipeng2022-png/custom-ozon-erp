# 单店 FBS / rFBS 货件统计

使用 Node.js 22 或更高版本，无需安装依赖。独立于 Java 同步任务，只访问 Ozon 的 POST /v4/posting/fbs/list。使用与 MainApp 相同的 OZON_STORES_JSON 环境变量（name、clientId、apiKey），按配置中的店名唯一匹配。先在本地确认店名与 Client ID 对应关系。不要在命令行、仓库、工单或日志中填写密钥。建议仅授权订单读取。

从仓库根目录运行，替换示例店名、截止日和逗号分隔的款号。不要在公开 CI 日志里运行。

    node --test tools/order-audit/audit.test.mjs
    node tools/order-audit/audit.mjs "Example Store" 2025-12-23 "N1234,XXP-0001"

输出为用户主目录下的 ozon-audit-日期-时间戳.json，含商业数据，请留在本机。不会上传报表。按莫斯科时间 in_process_at 归组，统计截止日当年、3–6 月（截至截止日）和最近 28 个完整日。三个窗口有重叠，不能相加。程序分段读取，按货件号去重，剔除同时出现的拆分父件。跨窗口拆分、状态更新和历史可查范围需要与后台抽样核对。

- level 分为 model（款式）、color（款内颜色）、size（款内尺码）和 sku（原始 offer_id）。四个层级独立汇总，切勿相加。颜色和尺码转大写。
- 如 2Q-N1234-white-9-12M，跳过第一段后按指定款号最长匹配，得到 N1234、WHITE、9-12M。支持带连字符的款号、复合颜色及无前缀旧货号。尺码支持数字、M/Y 与数字区间。核对 unmatched 中含目标款号但格式异常的货号，异常行不计入汇总。未提供的别名可能不会列出。无匹配行不代表零销量。
- orders 为分组内去重订单数，parcels 为货件数，units 为商品件数（含取消）。同一订单可含多个款式，不要跨组累加订单数。
- delivered、cancelled、other 均为查询时的状态件数。取消未区分发运阶段，其他状态包括在途。已送达未扣售后退货，不等于净留存。报表不涉及 FBO、评价、净利润或退货原因。
- 仅输出汇总，不保存原始响应、买家信息或订单号。接口错误、分页异常或冲突重复记录会停止生成报表。
## 可选的单店年龄段

在本地脚本旁放置 audit.private.json（禁止提交），或通过 OZON_AUDIT_PROFILE_JSON 注入同样的 JSON。环境变量优先。仅店名完全匹配时启用，其他店铺仍输出原四层。示例均为虚构值。

    {"store":"Example Store","category":"童装","prefixes":{"Q":"小童","R":"中童","S":"大童"},"overrides":{"1-BX088":"中童"}}

overrides 只匹配完整的前缀与款号组合，优先于 prefixes。配置键用大写。已识别款号但无对应规则的 SKU 标为未分类。age 层汇总所选款号并单独去重，同一订单跨年龄段时不能累加订单数。sku 层保留 age。category 仅说明店铺定位，不过滤商品。
