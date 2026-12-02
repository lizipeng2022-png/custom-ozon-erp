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
        public final BigDecimal unitCost;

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

    private String findSpreadsheetIdByNameOptional(String fileName) throws Exception {
        String query = "name = '" + fileName.replace("'", "\\'") + "' and mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false";
        FileList result = driveService.files().list()
                .setQ(query)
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

    public String findMonthlySpreadsheetId(String monthTableName, String folderId) throws Exception {
        StringBuilder query = new StringBuilder();
        query.append("name = '").append(monthTableName).append("' ");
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
            throw new IllegalStateException("未找到名为 [" + monthTableName + "] 的 Google 表格，请确认表格已创建并共享给服务账号邮箱！");
        }
        return files.get(0).getId();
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
        // 仅对当次同步批次内的新订单按主货号升序排序（各批次独立追加，不打乱历史已写入批次）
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
}
