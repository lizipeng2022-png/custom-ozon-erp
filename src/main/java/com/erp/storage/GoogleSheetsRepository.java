package com.erp.storage;

import com.erp.model.OrderItemRecord;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.SheetsScopes;
import com.google.api.services.sheets.v4.model.ValueRange;
import com.google.auth.http.HttpCredentialsAdapter;
import com.google.auth.oauth2.GoogleCredentials;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class GoogleSheetsRepository {

    public static final String DETAIL_SHEET = "订单明细";
    public static final String SUMMARY_SHEET = "采购汇总";

    private final Sheets sheetsService;
    private final String spreadsheetId;

    public GoogleSheetsRepository(String spreadsheetId, String credentialsJson) throws Exception {
        this.spreadsheetId = spreadsheetId;
        GoogleCredentials credentials = GoogleCredentials
                .fromStream(new ByteArrayInputStream(credentialsJson.getBytes(StandardCharsets.UTF_8)))
                .createScoped(Collections.singleton(SheetsScopes.SPREADSHEETS));

        this.sheetsService = new Sheets.Builder(
                GoogleNetHttpTransport.newTrustedTransport(),
                GsonFactory.getDefaultInstance(),
                new HttpCredentialsAdapter(credentials))
                .setApplicationName("Custom-Ozon-ERP")
                .build();
    }

    public void ensureHeaders() throws Exception {
        if (isCellEmpty(DETAIL_SHEET + "!A1:A1")) {
            appendRows(DETAIL_SHEET + "!A1", List.of(Arrays.asList(
                    "登记批次时间", "店铺名称", "货件编号", "商家货号(Offer ID)", "数量",
                    "按时发运截止", "订单接收时间", "仓库", "配送方式", "售价",
                    "Ozon SKU", "商品名称", "采购状态"
            )));
        }
        if (isCellEmpty(SUMMARY_SHEET + "!A1:A1")) {
            appendRows(SUMMARY_SHEET + "!A1", List.of(Arrays.asList(
                    "同步批次时间", "店铺名称", "商家货号(Offer ID)", "需采购总件数", "采购状态", "商品名称参考"
            )));
        }
    }

    public Set<String> getExistingPostingNumbers() throws Exception {
        Set<String> existing = new HashSet<>();
        ValueRange response = sheetsService.spreadsheets().values()
                .get(spreadsheetId, DETAIL_SHEET + "!C2:C")
                .execute();
        List<List<Object>> rows = response.getValues();
        if (rows != null) {
            for (List<Object> row : rows) {
                if (!row.isEmpty() && row.get(0) != null) {
                    existing.add(row.get(0).toString().trim());
                }
            }
        }
        return existing;
    }

    public void saveNewOrderItems(List<OrderItemRecord> newItems, String syncBatchTime) throws Exception {
        if (newItems.isEmpty()) return;

        List<List<Object>> detailRows = new ArrayList<>();
        Map<String, Integer> skuCountMap = new LinkedHashMap<>();

        for (OrderItemRecord item : newItems) {
            detailRows.add(Arrays.asList(
                    item.syncBatchTime,
                    item.storeName,
                    item.postingNumber,
                    item.offerId,
                    item.quantity,
                    item.shipmentDate,
                    item.inProcessAt,
                    item.warehouseName,
                    item.deliveryMethod,
                    item.price,
                    item.sku,
                    item.productName,
                    "待采购"
            ));

            String key = item.storeName + "|||" + item.offerId + "|||" + item.productName;
            skuCountMap.put(key, skuCountMap.getOrDefault(key, 0) + item.quantity);
        }

        appendRows(DETAIL_SHEET + "!A:M", detailRows);

        List<List<Object>> summaryRows = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : skuCountMap.entrySet()) {
            String[] parts = entry.getKey().split("\\|\\|\\|", 3);
            summaryRows.add(Arrays.asList(
                    syncBatchTime,
                    parts[0],
                    parts[1],
                    entry.getValue(),
                    "待采购",
                    parts[2]
            ));
        }
        appendRows(SUMMARY_SHEET + "!A:F", summaryRows);
    }

    private boolean isCellEmpty(String range) throws Exception {
        ValueRange check = sheetsService.spreadsheets().values().get(spreadsheetId, range).execute();
        return check.getValues() == null || check.getValues().isEmpty();
    }

    private void appendRows(String range, List<List<Object>> rows) throws Exception {
        ValueRange body = new ValueRange().setValues(rows);
        sheetsService.spreadsheets().values()
                .append(spreadsheetId, range, body)
                .setValueInputOption("USER_ENTERED")
                .execute();
    }
}
