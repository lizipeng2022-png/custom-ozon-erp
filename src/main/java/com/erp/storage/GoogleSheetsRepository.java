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
import java.util.*;

public class GoogleSheetsRepository {

    public static class CostEntry {
        public final String offerKey;
        public final String channel;
        public final BigDecimal unitCost;package com.erp.storage;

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
import com.google.api.client.http.HttpCredentialsAdapter;
import com.google.auth.oauth2.GoogleCredentials;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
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
                .setApplicationName("OzonERP")
                .build();

        this.sheetsService = new Sheets.Builder(transport, jsonFactory, requestInitializer)
                .setApplicationName("OzonERP")
                .build();
    }

    public Map<String, CostEntry> loadCostMapping(String sheetName, String spreadsheetId) throws Exception {
        Map<String, CostEntry> mapping = new HashMap<>();

        if (spreadsheetId == null || spreadsheetId.isBlank()) {
            FileList list = driveService.files().list()
                    .setQ("name = '" + sheetName + "' and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false")
                    .setFields("files(id, name)")
                    .execute();
            if (list.getFiles() != null && !list.getFiles().isEmpty()) {
                spreadsheetId = list.getFiles().get(0).getId();
            } else {
                System.err.println("⚠️ 未找到成本主表: " + sheetName);
                return mapping;
            }
        }

        ValueRange response = sheetsService.spreadsheets().values()
                .get(spreadsheetId, "A:D")
                .execute();

        List<List<Object>> values = response.getValues();
        if (values == null || values.size() <= 1) {
            return mapping;
        }

        for (int i = 1; i < values.size(); i++) {
            List<Object> row = values.get(i);
            if (row.isEmpty()) continue;

            String offerKey = row.get(0).toString().trim().toUpperCase(Locale.ROOT);
            String channel = row.size() > 1 ? row.get(1).toString().trim() : "";
            BigDecimal unitCost = null;

            if (row.size() > 2 && row.get(2) != null) {
                try {
                    String costStr = row.get(2).toString().replaceAll("[^0-9.]", "").trim();
                    if (!costStr.isEmpty()) {
                        unitCost = new BigDecimal(costStr);
                    }
                } catch (Exception ignored) {}
            }

            if (!offerKey.isEmpty()) {
                mapping.put(offerKey, new CostEntry(offerKey, channel, unitCost));
            }
        }
        return mapping;
    }

    public String findMonthlySpreadsheetId(String monthTableName, String folderId) throws Exception {
        String query = "name = '" + monthTableName + "' and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false";
        if (folderId != null && !folderId.isBlank()) {
            query += " and '" + folderId + "' in parents";
        }

        FileList list = driveService.files().list()
                .setQ(query)
                .setFields("files(id, name)")
                .execute();

        if (list.getFiles() != null && !list.getFiles().isEmpty()) {
            return list.getFiles().get(0).getId();
        }

        File fileMetadata = new File();
        fileMetadata.setName(monthTableName);
        fileMetadata.setMimeType("application/vnd.google-apps.spreadsheet");
        if (folderId != null && !folderId.isBlank()) {
            fileMetadata.setParents(Collections.singletonList(folderId));
        }

        File created = driveService.files().create(fileMetadata)
                .setFields("id")
                .execute();

        return created.getId();
    }

    public void ensureDailySheetExists(String spreadsheetId, String daySheetName) throws Exception {
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
        List<Sheet> sheets = spreadsheet.getSheets();
        boolean exists = false;

        if (sheets != null) {
            for (Sheet s : sheets) {
                if (s.getProperties().getTitle().equals(daySheetName)) {
                    exists = true;
                    break;
                }
            }
        }

        if (!exists) {
            AddSheetRequest addSheetRequest = new AddSheetRequest()
                    .setProperties(new SheetProperties().setTitle(daySheetName));

            Request request = new Request().setAddSheet(addSheetRequest);
            BatchUpdateSpreadsheetRequest batchRequest = new BatchUpdateSpreadsheetRequest()
                    .setRequests(Collections.singletonList(request));

            sheetsService.spreadsheets().batchUpdate(spreadsheetId, batchRequest).execute();

            ValueRange body = new ValueRange().setValues(Collections.singletonList(HEADERS));
            sheetsService.spreadsheets().values()
                    .update(spreadsheetId, daySheetName + "!A1", body)
                    .setValueInputOption("USER_ENTERED")
                    .execute();
        }
    }

    public Set<String> getAllMonthlyExistingPostings(String spreadsheetId) throws Exception {
        Set<String> postings = new HashSet<>();
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
        List<Sheet> sheets = spreadsheet.getSheets();

        if (sheets == null) return postings;

        for (Sheet sheet : sheets) {
            String title = sheet.getProperties().getTitle();
            try {
                ValueRange response = sheetsService.spreadsheets().values()
                        .get(spreadsheetId, title + "!B:B")
                        .execute();
                List<List<Object>> values = response.getValues();
                if (values != null && values.size() > 1) {
                    for (int i = 1; i < values.size(); i++) {
                        List<Object> row = values.get(i);
                        if (!row.isEmpty() && row.get(0) != null) {
                            String posting = row.get(0).toString().trim();
                            if (!posting.isEmpty()) {
                                postings.add(posting);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return postings;
    }

    public void saveDailyOrderDetails(String spreadsheetId, String daySheetName, List<OrderItemRecord> records) throws Exception {
        if (records == null || records.isEmpty()) return;

        ValueRange response = sheetsService.spreadsheets().values()
                .get(spreadsheetId, daySheetName + "!A:A")
                .execute();

        List<List<Object>> existingRows = response.getValues();
        int startRow = (existingRows == null) ? 1 : existingRows.size() + 1;

        if (startRow == 1) {
            ValueRange headerBody = new ValueRange().setValues(Collections.singletonList(HEADERS));
            sheetsService.spreadsheets().values()
                    .update(spreadsheetId, daySheetName + "!A1", headerBody)
                    .setValueInputOption("USER_ENTERED")
                    .execute();
            startRow = 2;
        }

        List<List<Object>> appendValues = new ArrayList<>();
        int index = startRow - 1;

        for (OrderItemRecord r : records) {
            List<Object> row = Arrays.asList(
                    index++,
                    r.postingNumber,
                    r.offerId,
                    r.purchaseChannel,
                    r.totalCost,
                    r.inProcessAt,
                    r.storeName
            );
            appendValues.add(row);
        }

        ValueRange body = new ValueRange().setValues(appendValues);
        sheetsService.spreadsheets().values()
                .append(spreadsheetId, daySheetName + "!A" + startRow, body)
                .setValueInputOption("USER_ENTERED")
                .execute();
    }

    public static String extractPrimaryOfferId(String offerIdField) {
        if (offerIdField == null || offerIdField.isBlank()) return "";
        String line = offerIdField.split("\n")[0].trim();
        int spaceIdx = line.indexOf(' ');
        if (spaceIdx != -1 && line.substring(0, spaceIdx).matches("\\d+个?")) {
            return line.substring(spaceIdx + 1).trim();
        }
        return line;
    }

    public static class ShipmentRow {
        public int rowIndex;
        public String postingNumber;
        public String offerIdRaw;
        public String primaryOfferId;
        public String totalCostStr;
        public BigDecimal totalCostNum;
        public String storeName;
    }

    public static class PurchaseOrderMeta {
        public String supplierName;
        public String trackingNumber;
        public BigDecimal purchasePrice;
        public BigDecimal freightFee;
    }

    public List<ShipmentRow> readDailyShipments(String spreadsheetId, String sheetName) throws Exception {
        List<ShipmentRow> rows = new ArrayList<>();
        ValueRange response = sheetsService.spreadsheets().values()
                .get(spreadsheetId, sheetName + "!A:G")
                .execute();

        List<List<Object>> values = response.getValues();
        if (values == null || values.size() <= 1) return rows;

        for (int i = 1; i < values.size(); i++) {
            List<Object> r = values.get(i);
            if (r.size() < 2) continue;

            ShipmentRow row = new ShipmentRow();
            row.rowIndex = i + 1;
            row.postingNumber = r.get(1).toString().trim();
            row.offerIdRaw = r.size() > 2 ? r.get(2).toString().trim() : "";
            row.primaryOfferId = extractPrimaryOfferId(row.offerIdRaw);
            row.totalCostStr = r.size() > 4 ? r.get(4).toString().trim() : "";
            row.storeName = r.size() > 6 ? r.get(6).toString().trim() : "";

            if (!row.totalCostStr.isEmpty()) {
                try {
                    row.totalCostNum = new BigDecimal(row.totalCostStr);
                } catch (Exception ignored) {}
            }
            rows.add(row);
        }
        return rows;
    }

    public Map<String, PurchaseOrderMeta> loadPurchaseOrderIndex(String spreadsheetId) throws Exception {
        Map<String, PurchaseOrderMeta> index = new HashMap<>();
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
        List<Sheet> sheets = spreadsheet.getSheets();
        if (sheets == null) return index;

        for (Sheet sheet : sheets) {
            String title = sheet.getProperties().getTitle();
            try {
                ValueRange response = sheetsService.spreadsheets().values()
                        .get(spreadsheetId, title + "!A:I")
                        .execute();
                List<List<Object>> values = response.getValues();
                if (values == null || values.size() <= 1) continue;

                for (int i = 1; i < values.size(); i++) {
                    List<Object> r = values.get(i);
                    if (r.size() < 4) continue;

                    String posting = r.get(1).toString().trim();
                    if (posting.isEmpty()) continue;

                    PurchaseOrderMeta meta = new PurchaseOrderMeta();
                    meta.supplierName = r.size() > 3 ? r.get(3).toString().trim() : "";
                    meta.trackingNumber = r.size() > 4 ? r.get(4).toString().trim() : "";

                    if (r.size() > 5 && r.get(5) != null) {
                        try {
                            String pStr = r.get(5).toString().replaceAll("[^0-9.]", "").trim();
                            if (!pStr.isEmpty()) meta.purchasePrice = new BigDecimal(pStr);
                        } catch (Exception ignored) {}
                    }

                    if (r.size() > 6 && r.get(6) != null) {
                        try {
                            String fStr = r.get(6).toString().replaceAll("[^0-9.]", "").trim();
                            if (!fStr.isEmpty()) meta.freightFee = new BigDecimal(fStr);
                        } catch (Exception ignored) {}
                    }
                    index.put(posting, meta);
                }
            } catch (Exception ignored) {}
        }
        return index;
    }

    public void ensureProfitSheetReady(String spreadsheetId) throws Exception {
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
        List<Sheet> sheets = spreadsheet.getSheets();
        boolean exists = false;

        if (sheets != null) {
            for (Sheet s : sheets) {
                if (s.getProperties().getTitle().equals("利润汇总")) {
                    exists = true;
                    break;
                }
            }
        }

        if (!exists) {
            AddSheetRequest addSheetRequest = new AddSheetRequest()
                    .setProperties(new SheetProperties().setTitle("利润汇总"));
            sheetsService.spreadsheets().batchUpdate(spreadsheetId,
                    new BatchUpdateSpreadsheetRequest().setRequests(Collections.singletonList(new Request().setAddSheet(addSheetRequest)))
            ).execute();

            List<Object> profitHeaders = Arrays.asList(
                    "货件编号", "店铺", "状态", "妥投时间", "货品/数量",
                    "采购成本", "采购运费", "销售收入(CNY)", "平台佣金(CNY)",
                    "配送费(CNY)", "退货费(CNY)", "其他服务费(CNY)",
                    "净利润(CNY)", "利润率", "供货商", "快递单号"
            );
            sheetsService.spreadsheets().values()
                    .update(spreadsheetId, "利润汇总!A1", new ValueRange().setValues(Collections.singletonList(profitHeaders)))
                    .setValueInputOption("USER_ENTERED")
                    .execute();
        }
    }

    public Set<String> getExistingProfitPostings(String spreadsheetId) throws Exception {
        Set<String> set = new HashSet<>();
        try {
            ValueRange response = sheetsService.spreadsheets().values()
                    .get(spreadsheetId, "利润汇总!A:A")
                    .execute();
            List<List<Object>> values = response.getValues();
            if (values != null && values.size() > 1) {
                for (int i = 1; i < values.size(); i++) {
                    List<Object> r = values.get(i);
                    if (!r.isEmpty() && r.get(0) != null) {
                        String p = r.get(0).toString().trim();
                        if (!p.isEmpty()) set.add(p);
                    }
                }
            }
        } catch (Exception ignored) {}
        return set;
    }

    public void appendProfitRows(String spreadsheetId, List<List<Object>> rows) throws Exception {
        if (rows == null || rows.isEmpty()) return;
        ValueRange body = new ValueRange().setValues(rows);
        sheetsService.spreadsheets().values()
                .append(spreadsheetId, "利润汇总!A1", body)
                .setValueInputOption("USER_ENTERED")
                .execute();
    }
}

        public CostEntry(String offerKey, String channel, BigDecimal unitCost) {
            this.offerKey = offerKey;
            this.channel = channel;
            this.unitCost = unitCost;
        }
    }

    private static final List<Object> HEADERS = Arrays.asList(
            "编号", "货件编号", "数量及货号", "采购渠道", "成本", "日期时间", "所属商店"
    );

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

        String existingRange = "'" + daySheetName + "'!A2:A";
        ValueRange existingSeq = sheetsService.spreadsheets().values()
                .get(spreadsheetId, existingRange)
                .execute();

        int nextSeq = 1;
        if (existingSeq.getValues() != null && !existingSeq.getValues().isEmpty()) {
            nextSeq = existingSeq.getValues().size() + 1;
        }

        List<List<Object>> rows = new ArrayList<>();
        for (OrderItemRecord item : sortedRecords) {
            rows.add(Arrays.asList(
                    nextSeq++,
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
