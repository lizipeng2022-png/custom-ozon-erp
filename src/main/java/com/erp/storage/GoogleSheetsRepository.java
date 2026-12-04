package com.erp.storage;

import com.erp.model.OrderItemRecord;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.json.gson.GsonFactory;
import com.google.api.services.drive.Drive;
import com.google.api.services.drive.DriveScopes;
import com.google.api.services.drive.model.File;
import com.google.api.services.drive.model.FileList;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.SheetsScopes;
import com.google.api.services.sheets.v4.model.*;
import com.google.auth.http.HttpCredentialsAdapter;
import com.google.auth.oauth2.GoogleCredentials;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class GoogleSheetsRepository {

    public static class CostEntry {
        public final String offerKey;
        public final String channel;
        public final BigDecimal unitCost;

        public CostEntry(String offerKey, String channel, BigDecimal unitCost) {
            this.offerKey = offerKey;
            this.channel = channel;
            this.unitCost = unitCost;
        }
    }

    private static final List<Object> HEADERS = Arrays.asList(
            "编号", "货件编号", "数量及货号", "快递单号", "成本", "日期时间", "所属商店"
    );

    private static final ZoneId BEIJING_ZONE = ZoneId.of("Asia/Shanghai");

    private final Drive driveService;
    private final Sheets sheetsService;

    public GoogleSheetsRepository(String credentialsJson) throws Exception {
        GoogleCredentials credentials = GoogleCredentials
                .fromStream(new ByteArrayInputStream(credentialsJson.getBytes(StandardCharsets.UTF_8)))
                .createScoped(Arrays.asList(SheetsScopes.SPREADSHEETS, DriveScopes.DRIVE));

        var transport = GoogleNetHttpTransport.newTrustedTransport();
        var jsonFactory = GsonFactory.getDefaultInstance();
        var requestInitializer = new HttpCredentialsAdapter(credentials);

        this.driveService = new Drive.Builder(transport, jsonFactory, requestInitializer)
                .setApplicationName("Custom-Ozon-ERP")
                .build();

        this.sheetsService = new Sheets.Builder(transport, jsonFactory, requestInitializer)
                .setApplicationName("Custom-Ozon-ERP")
                .build();
    }

    public Map<String, CostEntry> loadCostMapping(String costSheetName, String explicitCostSheetId) {
        Map<String, CostEntry> costMap = new LinkedHashMap<>();
        try {
            String spreadsheetId = explicitCostSheetId;
            if (spreadsheetId == null || spreadsheetId.isBlank()) {
                spreadsheetId = findSpreadsheetIdByNameOptional(costSheetName);
            }
            if (spreadsheetId == null) {
                System.out.printf("⚠️ 未找到采购成本主表 [%s]（或尚未共享给服务账号），本次将跳过成本自动填充。%n", costSheetName);
                return costMap;
            }

            Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
            if (spreadsheet.getSheets() == null || spreadsheet.getSheets().isEmpty()) {
                return costMap;
            }
            String firstSheetTitle = spreadsheet.getSheets().get(0).getProperties().getTitle();
            ValueRange response = sheetsService.spreadsheets().values()
                    .get(spreadsheetId, "'" + firstSheetTitle + "'!A2:C")
                    .execute();

            List<List<Object>> rows = response.getValues();
            if (rows == null || rows.isEmpty()) {
                System.out.printf("⚠️ 采购成本主表 [%s] 中暂无数据行。%n", costSheetName);
                return costMap;
            }

            for (List<Object> row : rows) {
                if (row.isEmpty() || row.get(0) == null) continue;
                String rawKey = row.get(0).toString().trim();
                if (rawKey.isEmpty()) continue;

                String channel = (row.size() > 1 && row.get(1) != null) ? row.get(1).toString().trim() : "";
                BigDecimal unitCost = null;
                if (row.size() > 2 && row.get(2) != null) {
                    String priceStr = row.get(2).toString().trim().replace("¥", "").replace("￥", "").replace(",", "");
                    if (!priceStr.isEmpty()) {
                        try {
                            unitCost = new BigDecimal(priceStr);
                        } catch (NumberFormatException ignored) {
                            System.err.printf("⚠️ 成本主表中货号 [%s] 的单价格式无效: [%s]%n", rawKey, priceStr);
                        }
                    }
                }
                costMap.put(rawKey.toUpperCase(Locale.ROOT), new CostEntry(rawKey, channel, unitCost));
            }
            System.out.printf("✅ 已成功加载采购成本主表 [%s]，共 %d 条价格规则。%n", costSheetName, costMap.size());
        } catch (Exception e) {
            System.err.printf("⚠️ 读取采购成本主表失败（已降级跳过）: %s%n", e.getMessage());
        }
        return costMap;
    }

    public String findSpreadsheetIdByNameOptional(String fileName, String folderId) throws Exception {
        StringBuilder query = new StringBuilder();
        query.append("name = '").append(fileName.replace("'", "\\'")).append("' ");
        query.append("and mimeType = 'application/vnd.google-apps.spreadsheet' ");
        query.append("and trashed = false ");
        if (folderId != null && !folderId.isBlank()) {
            query.append("and '").append(folderId.trim()).append("' in parents ");
        }

        FileList result = driveService.files().list()
                .setQ(query.toString())
                .setSpaces("drive")
                .setFields("files(id, name)")
                .setPageSize(10)
                .execute();
        List<File> files = result.getFiles();
        if (files == null || files.isEmpty()) {
            return null;
        }
        return files.get(0).getId();
    }

    private String findSpreadsheetIdByNameOptional(String fileName) throws Exception {
        return findSpreadsheetIdByNameOptional(fileName, null);
    }

    public String findMonthlySpreadsheetId(String monthTableName, String folderId) throws Exception {
        String id = findSpreadsheetIdByNameOptional(monthTableName, folderId);
        if (id == null) {
            throw new IllegalStateException("未找到名为 [" + monthTableName + "] 的 Google 表格，请确认表格已创建并共享给服务账号邮箱！");
        }
        return id;
    }

    public void ensureDailySheetExists(String spreadsheetId, String daySheetName) throws Exception {
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
        boolean exists = spreadsheet.getSheets().stream()
                .anyMatch(s -> daySheetName.equals(s.getProperties().getTitle()));

        if (!exists) {
            AddSheetRequest addSheet = new AddSheetRequest()
                    .setProperties(new SheetProperties().setTitle(daySheetName));
            BatchUpdateSpreadsheetRequest batchReq = new BatchUpdateSpreadsheetRequest()
                    .setRequests(Collections.singletonList(new Request().setAddSheet(addSheet)));
            sheetsService.spreadsheets().batchUpdate(spreadsheetId, batchReq).execute();
            System.out.println("已自动创建日工作表: " + daySheetName);
        }

        String headerRange = "'" + daySheetName + "'!A1:G1";
        ValueRange existingHeader = sheetsService.spreadsheets().values()
                .get(spreadsheetId, headerRange)
                .execute();

        if (existingHeader.getValues() == null || existingHeader.getValues().isEmpty()) {
            ValueRange body = new ValueRange().setValues(Collections.singletonList(HEADERS));
            sheetsService.spreadsheets().values()
                    .update(spreadsheetId, headerRange, body)
                    .setValueInputOption("USER_ENTERED")
                    .execute();
        }
    }

    public Set<String> getAllMonthlyExistingPostings(String spreadsheetId) throws Exception {
        Set<String> existing = new HashSet<>();
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
        if (spreadsheet.getSheets() == null || spreadsheet.getSheets().isEmpty()) {
            return existing;
        }

        List<String> ranges = new ArrayList<>();
        for (Sheet sheet : spreadsheet.getSheets()) {
            String title = sheet.getProperties().getTitle();
            ranges.add("'" + title + "'!B2:B");
        }

        BatchGetValuesResponse response = sheetsService.spreadsheets().values()
                .batchGet(spreadsheetId)
                .setRanges(ranges)
                .execute();

        if (response.getValueRanges() != null) {
            for (ValueRange vr : response.getValueRanges()) {
                if (vr.getValues() == null) continue;
                for (List<Object> row : vr.getValues()) {
                    if (!row.isEmpty() && row.get(0) != null) {
                        String posting = row.get(0).toString().trim();
                        if (!posting.isEmpty()) {
                            existing.add(posting);
                        }
                    }
                }
            }
        }
        return existing;
    }

    public void saveDailyOrderDetails(String spreadsheetId, String daySheetName, List<OrderItemRecord> records) throws Exception {
        List<OrderItemRecord> sortedRecords = new ArrayList<>(records);
        sortedRecords.sort(Comparator
                .comparing((OrderItemRecord r) -> extractPrimaryOfferId(r), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(r -> r.inProcessAt == null ? "" : r.inProcessAt));

        // 时间批次号前缀（北京时间 HH:mm），每批内部从 1 开始递增，例如 09:05-1, 09:05-2
        String batchTimePrefix = ZonedDateTime.now(BEIJING_ZONE).format(DateTimeFormatter.ofPattern("HH:mm"));
        int batchSeq = 1;

        List<List<Object>> rows = new ArrayList<>();
        for (OrderItemRecord item : sortedRecords) {
            String formattedSeq = batchTimePrefix + "-" + (batchSeq++);
            rows.add(Arrays.asList(
                    formattedSeq,
                    item.postingNumber,
                    item.offerId,
                    item.purchaseChannel,
                    item.totalCost,
                    item.inProcessAt,
                    item.storeName
            ));
        }

        ValueRange appendBody = new ValueRange().setValues(rows);
        sheetsService.spreadsheets().values()
                .append(spreadsheetId, "'" + daySheetName + "'!A:G", appendBody)
                .setValueInputOption("USER_ENTERED")
                .setInsertDataOption("INSERT_ROWS")
                .execute();
    }

    private String extractPrimaryOfferId(OrderItemRecord record) {
        if (record.productLines != null && !record.productLines.isEmpty() && record.productLines.get(0).offerId != null) {
            return record.productLines.get(0).offerId.trim();
        }
        if (record.offerId != null) {
            return record.offerId.replaceFirst("^\\d+个\\s*", "").trim();
        }
        return "";
    }

    // ================= 发货表与采购表反查 + 利润表读写扩展 =================

    public static class ShipmentRow {
        public String offerIdDisplay; // A列: 数量及货号
        public String postingNumber;  // B列: 订单号
    }

    public static class PurchaseOrderMeta {
        public String postingNumber;
        public String offerIdDisplay;
        public BigDecimal purchaseCost;
        public String storeName;
    }

    private static final List<Object> PROFIT_HEADERS = Arrays.asList(
            "订单日期", "订单号", "数量及货号", "行类型", "采购成本(RMB)",
            "收支项目", "收支金额(RMB)", "单单净利润(RMB)", "所属商店", "结算/状态说明"
    );

    public List<ShipmentRow> readDailyShipments(String shipmentSpreadsheetId, String daySheetName) throws Exception {
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(shipmentSpreadsheetId).execute();
        boolean sheetExists = spreadsheet.getSheets().stream()
                .anyMatch(s -> daySheetName.equals(s.getProperties().getTitle()));
        if (!sheetExists) {
            throw new IllegalStateException("发货表中不存在工作表 [" + daySheetName + "]，请确认仓库当天是否已建立对应日页签。");
        }

        ValueRange resp = sheetsService.spreadsheets().values()
                .get(shipmentSpreadsheetId, "'" + daySheetName + "'!A1:B")
                .execute();

        List<ShipmentRow> result = new ArrayList<>();
        List<List<Object>> rows = resp.getValues();
        if (rows == null || rows.isEmpty()) {
            return result;
        }

        for (int i = 0; i < rows.size(); i++) {
            List<Object> row = rows.get(i);
            if (row.size() < 2 || row.get(1) == null) continue;
            String colA = (row.get(0) != null) ? row.get(0).toString().trim() : "";
            String colB = row.get(1).toString().trim();
            if (colB.isEmpty()) continue;

            if (i == 0 && (colB.contains("订单号") || colB.contains("货件编号") || colA.contains("货号"))) {
                continue;
            }

            ShipmentRow item = new ShipmentRow();
            item.offerIdDisplay = colA;
            item.postingNumber = colB;
            result.add(item);
        }
        return result;
    }

    public Map<String, PurchaseOrderMeta> loadPurchaseOrderIndex(String purchaseSpreadsheetId) throws Exception {
        Map<String, PurchaseOrderMeta> index = new HashMap<>();
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(purchaseSpreadsheetId).execute();
        if (spreadsheet.getSheets() == null || spreadsheet.getSheets().isEmpty()) {
            return index;
        }

        List<String> ranges = new ArrayList<>();
        for (Sheet sheet : spreadsheet.getSheets()) {
            String title = sheet.getProperties().getTitle();
            ranges.add("'" + title + "'!A2:G");
        }

        BatchGetValuesResponse response = sheetsService.spreadsheets().values()
                .batchGet(purchaseSpreadsheetId)
                .setRanges(ranges)
                .execute();

        if (response.getValueRanges() != null) {
            for (ValueRange vr : response.getValueRanges()) {
                if (vr.getValues() == null) continue;
                for (List<Object> row : vr.getValues()) {
                    if (row.size() < 2 || row.get(1) == null) continue;
                    String posting = row.get(1).toString().trim();
                    if (posting.isEmpty()) continue;

                    PurchaseOrderMeta meta = new PurchaseOrderMeta();
                    meta.postingNumber = posting;
                    meta.offerIdDisplay = (row.size() > 2 && row.get(2) != null) ? row.get(2).toString().trim() : "";

                    BigDecimal cost = BigDecimal.ZERO;
                    if (row.size() > 4 && row.get(4) != null) {
                        String costStr = row.get(4).toString().trim().replace("¥", "").replace("￥", "").replace(",", "");
                        if (!costStr.isEmpty()) {
                            try {
                                cost = new BigDecimal(costStr);
                            } catch (NumberFormatException ignored) {}
                        }
                    }
                    meta.purchaseCost = cost;
                    meta.storeName = (row.size() > 6 && row.get(6) != null) ? row.get(6).toString().trim() : "";
                    index.put(posting, meta);
                }
            }
        }
        return index;
    }

    public int ensureProfitSheetReady(String profitSpreadsheetId, String profitSheetName) throws Exception {
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(profitSpreadsheetId).execute();
        boolean exists = spreadsheet.getSheets().stream()
                .anyMatch(s -> profitSheetName.equals(s.getProperties().getTitle()));

        if (!exists) {
            AddSheetRequest addSheet = new AddSheetRequest()
                    .setProperties(new SheetProperties().setTitle(profitSheetName));
            BatchUpdateSpreadsheetRequest batchReq = new BatchUpdateSpreadsheetRequest()
                    .setRequests(Collections.singletonList(new Request().setAddSheet(addSheet)));
            sheetsService.spreadsheets().batchUpdate(profitSpreadsheetId, batchReq).execute();
            System.out.println("已自动创建利润表工作表: " + profitSheetName);
        }

        String headerRange = "'" + profitSheetName + "'!A1:J1";
        ValueRange existingHeader = sheetsService.spreadsheets().values()
                .get(profitSpreadsheetId, headerRange)
                .execute();

        if (existingHeader.getValues() == null || existingHeader.getValues().isEmpty()) {
            ValueRange body = new ValueRange().setValues(Collections.singletonList(PROFIT_HEADERS));
            sheetsService.spreadsheets().values()
                    .update(profitSpreadsheetId, headerRange, body)
                    .setValueInputOption("USER_ENTERED")
                    .execute();
        }

        ValueRange existingColB = sheetsService.spreadsheets().values()
                .get(profitSpreadsheetId, "'" + profitSheetName + "'!B2:B")
                .execute();
        int existingRows = (existingColB.getValues() == null) ? 0 : existingColB.getValues().size();
        return existingRows + 2;
    }

    public Set<String> getExistingProfitPostings(String profitSpreadsheetId, String profitSheetName) throws Exception {
        Set<String> existing = new HashSet<>();
        ValueRange resp = sheetsService.spreadsheets().values()
                .get(profitSpreadsheetId, "'" + profitSheetName + "'!B2:B")
                .execute();
        if (resp.getValues() != null) {
            for (List<Object> row : resp.getValues()) {
                if (!row.isEmpty() && row.get(0) != null) {
                    String p = row.get(0).toString().trim();
                    if (!p.isEmpty()) existing.add(p);
                }
            }
        }
        return existing;
    }

    public void appendProfitRows(String profitSpreadsheetId, String profitSheetName, List<com.erp.model.ProfitRowRecord> records) throws Exception {
        if (records == null || records.isEmpty()) return;

        List<List<Object>> rows = new ArrayList<>();
        for (com.erp.model.ProfitRowRecord r : records) {
            rows.add(Arrays.asList(
                    r.orderDate,
                    r.postingNumber,
                    r.offerIdDisplay,
                    r.rowType,
                    r.purchaseCost == null ? "" : r.purchaseCost,
                    r.itemTitle,
                    r.amount == null ? "" : r.amount,
                    r.netProfitFormula == null ? "" : r.netProfitFormula,
                    r.storeName,
                    r.statusNote
            ));
        }

        ValueRange appendBody = new ValueRange().setValues(rows);
        sheetsService.spreadsheets().values()
                .append(profitSpreadsheetId, "'" + profitSheetName + "'!A:J", appendBody)
                .setValueInputOption("USER_ENTERED")
                .setInsertDataOption("INSERT_ROWS")
                .execute();
    }
}
