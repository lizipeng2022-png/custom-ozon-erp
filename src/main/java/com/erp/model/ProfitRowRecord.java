package com.erp.model;

import java.math.BigDecimal;

public class ProfitRowRecord {
    public String orderDate;        // A列: 订单日期 (如 2026-12-01)
    public String postingNumber;    // B列: 订单号
    public String offerIdDisplay;   // C列: 数量及货号
    public String rowType;          // D列: 行类型 (主行-收入与汇总 / 明细-平台扣费 / 异常-未签收)
    public BigDecimal purchaseCost; // E列: 采购成本(RMB) - 仅首行填写，明细行留空
    public String itemTitle;        // F列: 收支项目
    public BigDecimal amount;       // G列: 收支金额(RMB)
    public String netProfitFormula; // H列: 单单净利润公式 - 仅主行填写
    public String storeName;        // I列: 所属商店
    public String statusNote;       // J列: 结算/状态说明
}
