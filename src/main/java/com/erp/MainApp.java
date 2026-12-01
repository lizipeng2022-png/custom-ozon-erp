package com.erp;

import com.erp.client.OzonApiClient;
import com.erp.model.OrderItemRecord;
import com.erp.model.StoreConfig;
import com.erp.storage.GoogleSheetsRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

public class MainApp {

    public static void main(String[] args) throws Exception {
        String storesJson = getEnvOrThrow("OZON_STORES_JSON");
        String googleCredsJson = getEnvOrThrow("GOOGLE_CREDENTIALS_JSON");
        String driveFolderId = System.getenv("GOOGLE_DRIVE_FOLDER_ID");

        ZonedDateTime nowBeijing = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"));
        String monthTableName = nowBeijing.format(DateTimeFormatter.ofPattern("yyyyMM"));
        String daySheetName = nowBeijing.format(DateTimeFormatter.ofPattern("d"));
        String syncDateTime = nowBeijing.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

        System.out.printf("当前同步目标 -> 月份表: [%s], 日表格: [%s], 同步时间: [%s]%n",
                monthTableName, daySheetName, syncDateTime);

        ObjectMapper mapper = new ObjectMapper();
        List<StoreConfig> stores = mapper.readValue(storesJson, new TypeReference<>() {});

        OzonApiClient ozonClient = new OzonApiClient();
        GoogleSheetsRepository sheetsRepo = new GoogleSheetsRepository(googleCredsJson);

        String monthlySpreadsheetId = sheetsRepo.findMonthlySpreadsheetId(monthTableName, driveFolderId);
        sheetsRepo.ensureDailySheetExists(monthlySpreadsheetId, daySheetName);

        Set<String> existingPostings = sheetsRepo.getAllMonthlyExistingPostings(monthlySpreadsheetId);
        System.out.println("本月已登记历史货件总数: " + existingPostings.size());

        List<OrderItemRecord> allNewPostings = new ArrayList<>();
       for (StoreConfig store : stores) {
    try {
        System.out.println("正在拉取店铺: " + store.name);
        List<OrderItemRecord> fetched = ozonClient.fetchAwaitingPackagingPostings(store, syncDateTime);
        List<OrderItemRecord> newOnes = fetched.stream()
                .filter(item -> existingPostings.add(item.postingNumber))
                .toList();
        System.out.printf("店铺 [%s] 待备货货件总数: %d，其中新增未登记: %d%n",
                store.name, fetched.size(), newOnes.size());
        allNewPostings.addAll(newOnes);
    } catch (Exception e) {
        System.err.printf("❌ 店铺 [%s] 同步异常（已跳过并继续其余店铺）: %s%n", store.name, e.getMessage());
    }
}

        if (allNewPostings.isEmpty()) {
            System.out.println("本次同步没有新增的等待备货订单。");
            return;
        }

        sheetsRepo.saveDailyOrderDetails(monthlySpreadsheetId, daySheetName, allNewPostings);
        System.out.println("同步完成！已写入日工作表 [" + daySheetName + "] 新增货件数: " + allNewPostings.size());
    }

    private static String getEnvOrThrow(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("未配置环境变量: " + key);
        }
        return val;
    }
}
