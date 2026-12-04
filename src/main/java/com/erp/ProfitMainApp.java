package com.erp;

import com.erp.client.OzonApiClient;
import com.erp.client.OzonApiClient.FinanceOperationItem;
import com.erp.client.OzonApiClient.PostingStatusInfo;
import com.erp.client.OzonApiClient.ServiceFeeItem;
import com.erp.model.ProfitRowRecord;
import com.erp.model.StoreConfig;
import com.erp.storage.GoogleSheetsRepository;
import com.erp.storage.GoogleSheetsRepository.PurchaseOrderMeta;
import com.erp.storage.GoogleSheetsRepository.ShipmentRow;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class ProfitMainApp {

    private static final Map<String, String> SERVICE_NAME_CN = Map.ofEntries(
            Map.entry("MarketplaceServiceItemDelivToCustomer", "尾程配送服务费 (最后一英里)"),
            Map.entry("MarketplaceServiceItemDirectFlowTrans", "国际干线运输代理费"),
            Map.entry("MarketplaceServiceItemDropoffFF", "发货仓/集货点操作费"),
            Map.entry("MarketplaceServiceItemDropoffPVZ", "自提点交货操作费"),
            Map.entry("MarketplaceServiceItemDropoffSC", "分拣中心交货操作费"),
            Map.entry("MarketplaceServiceItemFulfillment", "订单履约服务费"),
            Map.entry("MarketplaceServiceItemPickup", "上门揽收服务费"),
            Map.entry("MarketplaceServiceItemReturnAfterDelivToCustomer", "买家签收后退货处理费"),
            Map.entry("MarketplaceServiceItemReturnFlowTrans", "退货逆向跨境物流费"),
            Map.entry("MarketplaceServiceItemReturnNotDelivToCustomer", "未送达退回处理费"),
            Map.entry("MarketplaceServiceItemReturnPartGoodsCustomer", "部分退货处理费"),
            Map.entry("MarketplaceRedistributionOfAcquiringOperation", "买家支付收单/电子服务费"),
            Map.entry("ItemAdvertisement", "商品推广/星星商品广告费")
    );

    public static void main(String[] args) {
        try {
            String targetDateRaw = getRequiredEnv("TARGET_DATE").trim();
            if (!targetDateRaw.matches("\\d{8}")) {
                throw new IllegalArgumentException("TARGET_DATE 格式必须为 8 位数字（如 20261201），当前输入: " + targetDateRaw);
            }

            LocalDate targetDate = LocalDate.parse(targetDateRaw, DateTimeFormatter.BASIC_ISO_DATE);
            String yearMonth = targetDateRaw.substring(0, 6);
            String prevYearMonth = targetDate.minusMonths(1).format(DateTimeFormatter.ofPattern("yyyyMM"));
            String daySheet = String.valueOf(targetDate.getDayOfMonth());
            String formattedOrderDate = targetDate.format(DateTimeFormatter.ISO_LOCAL_DATE);

            String shipmentMonthTable = "发货表_" + yearMonth;
            String purchaseMonthTable = "采购表_" + yearMonth;
            String prevPurchaseMonthTable = "采购表_" + prevYearMonth;
            String profitMonthTable = "利润表_" + yearMonth;
            String profitMainSheet = targetDate.getMonthValue() + "月利润明细";

            String storesJson = getRequiredEnv("OZON_STORES_JSON");
            String googleCredsJson = getRequiredEnv("GOOGLE_CREDENTIALS_JSON");
            String folderId = System.getenv("GOOGLE_DRIVE_FOLDER_ID");

            ObjectMapper mapper = new ObjectMapper();
            List<StoreConfig> stores = mapper.readValue(storesJson, new TypeReference<List<StoreConfig>>() {});
            Map<String, StoreConfig> storeMap = new HashMap<>();
            for (StoreConfig s : stores) {
                storeMap.put(s.name.trim(), s);
            }

            OzonApiClient ozonClient = new OzonApiClient();
            GoogleSheetsRepository sheetsRepo = new GoogleSheetsRepository(googleCredsJson);

            System.out.printf("开始生成单日利润表 | 目标日期: %s | 发货来源: [%s -> %s] | 采购匹配: [%s] | 写入目标: [%s -> %s]%n",
                    formattedOrderDate, shipmentMonthTable, daySheet, purchaseMonthTable, profitMonthTable, profitMainSheet);

            String shipmentSpreadsheetId = sheetsRepo.findMonthlySpreadsheetId(shipmentMonthTable, folderId);
            String purchaseSpreadsheetId = sheetsRepo.findMonthlySpreadsheetId(purchaseMonthTable, folderId);
            String profitSpreadsheetId = sheetsRepo.findMonthlySpreadsheetId(profitMonthTable, folderId);

            List<ShipmentRow> shipments = sheetsRepo.readDailyShipments(shipmentSpreadsheetId, daySheet);
            if (shipments.isEmpty()) {
                System.out.println("该日发货表无任何数据，程序正常结束。");
                return;
            }

            Map<String, PurchaseOrderMeta> purchaseIndex = sheetsRepo.loadPurchaseOrderIndex(purchaseSpreadsheetId);
            String prevPurchaseSpreadsheetId = sheetsRepo.findSpreadsheetIdByNameOptional(prevPurchaseMonthTable, folderId);
            if (prevPurchaseSpreadsheetId != null) {
                Map<String, PurchaseOrderMeta> prevIndex = sheetsRepo.loadPurchaseOrderIndex(prevPurchaseSpreadsheetId);
                for (Map.Entry<String, PurchaseOrderMeta> entry : prevIndex.entrySet()) {
                    purchaseIndex.putIfAbsent(entry.getKey(), entry.getValue());
                }
            }

            List<String> unmatchedPostings = new ArrayList<>();
            for (ShipmentRow ship : shipments) {
                if (!purchaseIndex.containsKey(ship.postingNumber)) {
                    unmatchedPostings.add(ship.postingNumber);
                }
            }
            if (!unmatchedPostings.isEmpty()) {
                throw new IllegalStateException(String.format(
                        "发货表中有 %d 个订单在采购表 [%s]（及上月采购表）中未匹配到记录，请核对单号是否录错或补录采购表！未匹配订单号: %s",
                        unmatchedPostings.size(), purchaseMonthTable, String.join(", ", unmatchedPostings)
                ));
            }

            int currentRowIndex = sheetsRepo.ensureProfitSheetReady(profitSpreadsheetId, profitMainSheet);
            Set<String> existingPostings = sheetsRepo.getExistingProfitPostings(profitSpreadsheetId, profitMainSheet);

            List<ProfitRowRecord> allRowsToAppend = new ArrayList<>();
            int processedCount = 0;
            int skippedDuplicateCount = 0;
            int unDeliveredCount = 0;

            for (ShipmentRow ship : shipments) {
                if (existingPostings.contains(ship.postingNumber)) {
                    skippedDuplicateCount++;
                    continue;
                }

                PurchaseOrderMeta meta = purchaseIndex.get(ship.postingNumber);
                String offerDisplay = (ship.offerIdDisplay != null && !ship.offerIdDisplay.isBlank())
                        ? ship.offerIdDisplay : meta.offerIdDisplay;

                StoreConfig store = storeMap.get(meta.storeName);
                if (store == null) {
                    throw new IllegalStateException(String.format(
                            "订单 [%s] 在采购表中记录的所属商店 [%s] 未在 OZON_STORES_JSON 中配置，请检查店铺名称！",
                            ship.postingNumber, meta.storeName
                    ));
                }

                PostingStatusInfo statusInfo = ozonClient.fetchPostingStatus(store, ship.postingNumber);
                List<FinanceOperationItem> operations = ozonClient.fetchFinanceTransactionsByPosting(store, ship.postingNumber);

                boolean hasSettlement = !operations.isEmpty();
                boolean isDelivered = "delivered".equalsIgnoreCase(statusInfo.status);

                if (!hasSettlement && !isDelivered) {
                    ProfitRowRecord abnormalRow = new ProfitRowRecord();
                    abnormalRow.orderDate = formattedOrderDate;
                    abnormalRow.postingNumber = ship.postingNumber;
                    abnormalRow.offerIdDisplay = offerDisplay;
                    abnormalRow.rowType = "异常-未签收";
                    abnormalRow.purchaseCost = meta.purchaseCost;
                    abnormalRow.itemTitle = "【未签收/待人工排查】";
                    abnormalRow.amount = BigDecimal.ZERO;
                    abnormalRow.netProfitFormula = "= -E" + currentRowIndex;
                    abnormalRow.storeName = meta.storeName;
                    abnormalRow.statusNote = "当前状态: " + statusInfo.status;

                    allRowsToAppend.add(abnormalRow);
                    currentRowIndex++;
                    unDeliveredCount++;
                    processedCount++;
                    continue;
                }

                BigDecimal totalSalesIncome = BigDecimal.ZERO;
                List<ProfitRowRecord> detailFeeRows = new ArrayList<>();
                String latestOpDate = statusInfo.deliveredAt != null && !statusInfo.deliveredAt.isBlank()
                        ? statusInfo.deliveredAt + " 已签收"
                        : "已出账结算";

                for (FinanceOperationItem op : operations) {
                    if (op.operationDate != null && !op.operationDate.isBlank()) {
                        latestOpDate = op.operationDate + " 结算";
                    }

                    if (op.accrualsForSale.compareTo(BigDecimal.ZERO) != 0) {
                        totalSalesIncome = totalSalesIncome.add(op.accrualsForSale);
                    }

                    if (op.saleCommission.compareTo(BigDecimal.ZERO) != 0) {
                        detailFeeRows.add(buildDetailRow(
                                formattedOrderDate, ship.postingNumber, offerDisplay, meta.storeName,
                                "Ozon销售代理佣金", op.saleCommission, latestOpDate
                        ));
                    }

                    if (op.deliveryCharge.compareTo(BigDecimal.ZERO) != 0) {
                        detailFeeRows.add(buildDetailRow(
                                formattedOrderDate, ship.postingNumber, offerDisplay, meta.storeName,
                                "物流配送费用", op.deliveryCharge, latestOpDate
                        ));
                    }
                    if (op.returnDeliveryCharge.compareTo(BigDecimal.ZERO) != 0) {
                        detailFeeRows.add(buildDetailRow(
                                formattedOrderDate, ship.postingNumber, offerDisplay, meta.storeName,
                                "退货物流费用", op.returnDeliveryCharge, latestOpDate
                        ));
                    }

                    for (ServiceFeeItem srv : op.services) {
                        String cnName = translateServiceName(srv.name);
                        detailFeeRows.add(buildDetailRow(
                                formattedOrderDate, ship.postingNumber, offerDisplay, meta.storeName,
                                cnName, srv.price, latestOpDate
                        ));
                    }

                    if (op.accrualsForSale.compareTo(BigDecimal.ZERO) == 0
                            && op.saleCommission.compareTo(BigDecimal.ZERO) == 0
                            && op.deliveryCharge.compareTo(BigDecimal.ZERO) == 0
                            && op.returnDeliveryCharge.compareTo(BigDecimal.ZERO) == 0
                            && op.services.isEmpty()
                            && op.amount.compareTo(BigDecimal.ZERO) != 0) {
                        String title = (op.operationTypeName != null && !op.operationTypeName.isBlank())
                                ? op.operationTypeName : op.operationType;
                        detailFeeRows.add(buildDetailRow(
                                formattedOrderDate, ship.postingNumber, offerDisplay, meta.storeName,
                                title, op.amount, latestOpDate
                        ));
                    }
                }

                int mainRowNum = currentRowIndex;
                int detailCount = detailFeeRows.size();

                ProfitRowRecord mainRow = new ProfitRowRecord();
                mainRow.orderDate = formattedOrderDate;
                mainRow.postingNumber = ship.postingNumber;
                mainRow.offerIdDisplay = offerDisplay;
                mainRow.rowType = "主行-收入与汇总";
                mainRow.purchaseCost = meta.purchaseCost;
                mainRow.itemTitle = "商品销售收入";
                mainRow.amount = totalSalesIncome;
                if (detailCount > 0) {
                    int startDetail = mainRowNum + 1;
                    int endDetail = mainRowNum + detailCount;
                    mainRow.netProfitFormula = String.format("=G%d+SUM(G%d:G%d)-E%d", mainRowNum, startDetail, endDetail, mainRowNum);
                } else {
                    mainRow.netProfitFormula = String.format("=G%d-E%d", mainRowNum, mainRowNum);
                }
                mainRow.storeName = meta.storeName;
                mainRow.statusNote = latestOpDate;

                allRowsToAppend.add(mainRow);
                allRowsToAppend.addAll(detailFeeRows);
                currentRowIndex += (1 + detailCount);
                processedCount++;

                Thread.sleep(150);
            }

            if (!allRowsToAppend.isEmpty()) {
                sheetsRepo.appendProfitRows(profitSpreadsheetId, profitMainSheet, allRowsToAppend);
            }

            System.out.printf("✅ 单日利润表生成完成！处理发货订单数: %d（其中未签收异常单: %d），跳过已存在订单: %d，共写入行数: %d%n",
                    processedCount, unDeliveredCount, skippedDuplicateCount, allRowsToAppend.size());

        } catch (Exception e) {
            System.err.println("❌ 利润表生成失败: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static ProfitRowRecord buildDetailRow(String orderDate, String postingNumber, String offerDisplay,
                                                  String storeName, String title, BigDecimal amount, String note) {
        ProfitRowRecord detail = new ProfitRowRecord();
        detail.orderDate = orderDate;
        detail.postingNumber = postingNumber;
        detail.offerIdDisplay = offerDisplay;
        detail.rowType = "明细-平台扣费";
        detail.purchaseCost = null;
        detail.itemTitle = title;
        detail.amount = amount;
        detail.netProfitFormula = null;
        detail.storeName = storeName;
        detail.statusNote = note;
        return detail;
    }

    private static String translateServiceName(String rawName) {
        if (rawName == null || rawName.isBlank()) return "其他平台服务费";
        return SERVICE_NAME_CN.getOrDefault(rawName.trim(), rawName.trim());
    }

    private static String getRequiredEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("缺少必要的环境变量: " + key);
        }
        return val;
    }
}
