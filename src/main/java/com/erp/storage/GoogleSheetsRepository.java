package com.erp.storage;

import com.erp.model.OrderItemRecord;
import com.google.api.client.googleapis.javanet.GoogleNetHttpTransport;
import com.google.api.client.http.javanet.NetHttpTransport;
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
import java.nio.charset.StandardCharsets;
import java.util.*;

public class GoogleSheetsRepository {

    private final Sheets sheetsService;
    private final Drive driveService;

    public GoogleSheetsRepository(String credentialsJson) throws Exception {
        GoogleCredentials credentials = GoogleCredentials
                .fromStream(new ByteArrayInputStream(credentialsJson.getBytes(StandardCharsets.UTF_8)))
                .createScoped(Arrays.asList(SheetsScopes.SPREADSHEETS, DriveScopes.DRIVE_READONLY));

        NetHttpTransport transport = GoogleNetHttpTransport.newTrustedTransport();
        GsonFactory jsonFactory = GsonFactory.getDefaultInstance();
        HttpCredentialsAdapter requestInitializer = new HttpCredentialsAdapter(credentials);

        this.sheetsService = new Sheets.Builder(transport, jsonFactory, requestInitializer)
                .setApplicationName("Custom-Ozon-ERP")
                .build();

        this.driveService = new Drive.Builder(transport, jsonFactory, requestInitializer)
                .setApplicationName("Custom-Ozon-ERP")
                .build();
    }

    public String findMonthlySpreadsheetId(String monthTitle, String folderId) throws Exception {
        StringBuilder query = new StringBuilder();
        query.append("name = '").append(monthTitle).append("' ");
        query.append("and mimeType = 'application/vnd.google-apps.spreadsheet' ");
        query.append("and trashed = false ");
        if (folderId != null && !folderId.isBlank()) {
            query.append("and '").append(folderId.trim()).append("' in parents ");
        }

        FileList result = driveService.files().list()
                .setQ(query.toString())
                .setSpaces("drive")
                .setFields("files(id, name)")
                .execute();

        List<File> files = result.getFiles();
        if (files == null || files.isEmpty()) {
            throw new IllegalStateException(String.format(
                    "未找到名为 [%s] 的 Google 表格！请确认已在 Google Sheets 创建该月份表格并共享给服务账号。", monthTitle
            ));
        }
        return files.get(0).getId();
    }

    public void ensureDailySheetExists(String spreadsheetId, String daySheetName) throws Exception {
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();
        boolean exists = spreadsheet.getSheets().stream()
                .anyMatch(s -> daySheetName.equals(s.getProperties().getTitle()));

        if (!exists) {
            AddSheetRequest addSheetRequest = new AddSheetRequest()
                    .setProperties(new SheetProperties().setTitle(daySheetName));
            BatchUpdateSpreadsheetRequest batchRequest = new BatchUpdateSpreadsheetRequest()
                    .setRequests(List.of(new Request().setAddSheet(addSheetRequest)));
            sheetsService.spreadsheets().batchUpdate(spreadsheetId, batchRequest).execute();
            System.out.println("已自动创建日工作表: " + daySheetName);
        }

        String headerRange = "'" + daySheetName + "'!A1:G1";
        ValueRange check = sheetsService.spreadsheets().values().get(spreadsheetId, headerRange).execute();
        if (check.getValues() == null || check.getValues().isEmpty()) {
            List<List<Object>> headers = List.of(Arrays.asList(
                    "编号", "货件编号", "数量及货号", "采购渠道", "成本", "日期时间", "所属商店"
            ));
            appendRows(spreadsheetId, "'" + daySheetName + "'!A1", headers);
        }
    }

    public Set<String> getAllMonthlyExistingPostings(String spreadsheetId) throws Exception {
        Set<String> existing = new HashSet<>();
        Spreadsheet spreadsheet = sheetsService.spreadsheets().get(spreadsheetId).execute();

        for (Sheet sheet : spreadsheet.getSheets()) {
            String title = sheet.getProperties().getTitle();
            try {
                ValueRange response = sheetsService.spreadsheets().values()
                        .get(spreadsheetId, "'" + title + "'!B2:B")
                        .execute();
                List<List<Object>> rows = response.getValues();
                if (rows != null) {
                    for (List<Object> row : rows) {
                        if (!row.isEmpty() && row.get(0) != null) {
                            existing.add(row.get(0).toString().trim());
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return existing;
    }

    public int getNextSequenceNumber(String spreadsheetId, String daySheetName) throws Exception {
        ValueRange response = sheetsService.spreadsheets().values()
                .get(spreadsheetId, "'" + daySheetName + "'!A2:A")
                .execute();
        List<List<Object>> rows = response.getValues();
        if (rows == null || rows.isEmpty()) {
            return 1;
        }
        int maxSeq = 0;
        for (List<Object> row : rows) {
            if (!row.isEmpty() && row.get(0) != null) {
                try {
                    int val = Integer.parseInt(row.get(0).toString().trim());
                    if (val > maxSeq) maxSeq = val;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return maxSeq + 1;
    }

    public void saveDailyOrderDetails(String spreadsheetId, String daySheetName, List<OrderItemRecord> newItems) throws Exception {
        if (newItems.isEmpty()) return;

        int nextSeq = getNextSequenceNumber(spreadsheetId, daySheetName);
        List<List<Object>> rows = new ArrayList<>();

        for (OrderItemRecord item : newItems) {
            rows.add(Arrays.asList(
                    nextSeq++,
                    item.postingNumber,
                    item.offerId,
                    "",
                    "",
                    item.syncBatchTime,
                    item.storeName
            ));
        }

        appendRows(spreadsheetId, "'" + daySheetName + "'!A:G", rows);
    }

    private void appendRows(String spreadsheetId, String range, List<List<Object>> rows) throws Exception {
        ValueRange body = new ValueRange().setValues(rows);
        sheetsService.spreadsheets().values()
                .append(spreadsheetId, range, body)
                .setValueInputOption("USER_ENTERED")
                .execute();
    }
}
