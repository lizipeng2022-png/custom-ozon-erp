# 单店 FBS / rFBS 货件统计

使用 Node.js 22 或更高版本，无需安装依赖。独立于 Java 同步任务，只访问 Ozon 的 POST /v4/posting/fbs/list。使用与 MainApp 相同的 OZON_STORES_JSON 环境变量（name、clientId、apiKey），按配置中的店名唯一匹配。先在本地确认店名与 Client ID 对应关系。不要在命令行、仓库、工单或日志中填写密钥。建议仅授权订单读取。

从仓库根目录运行，替换示例店名、截止日和逗号分隔的款号。不要在公开 CI 日志里运行。

    node --test tools/order-audit/audit.test.mjs
    node tools/order-audit/audit.mjs "Example Store" 2025-12-23 "N1234,XXP-0001"

输出为用户主目录下的 ozon-audit-日期-时间戳.json，含商业数据，请留在本机。不会上传报表。按莫斯科时间 in_process_at 归组，统计截止日当年、3–6 月（截至截止日）和最近 28 个完整日。三个窗口有重叠，不能相加。程序分段读取，按货件号去重，剔除同时出现的拆分父件。跨窗口拆分、状态更新和历史可查范围需要与后台抽样核对。

- level 为 model 或 sku，两层不可相加。sku 层按 offer_id 统计。款号前支持 1、1Z、1X、1D 前缀，格式如 1Z-N1234-white-140。请核对 unmatched 和 ?，未识别的别名可能不会列出。无匹配行不代表零销量。
- orders 为分组内去重订单数，parcels 为货件数，units 为商品件数（含取消）。同一订单可含多个款式，不要跨组累加订单数。
- delivered、cancelled、other 均为查询时的状态件数。取消未区分发运阶段，其他状态包括在途。已送达未扣售后退货，不等于净留存。报表不涉及 FBO、评价、净利润或退货原因。
- 仅输出汇总，不保存原始响应、买家信息或订单号。接口错误、分页异常或冲突重复记录会停止生成报表。