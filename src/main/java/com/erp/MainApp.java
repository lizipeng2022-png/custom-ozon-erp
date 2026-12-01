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
        String sheetId = getEnvOrThrow("GOOGLE_SHEET_ID");
        String googleCredsJson = getEnvOrThrow("GOOGLE_CREDENTIALS_JSON");

        ObjectMapper mapper = new ObjectMapper();
        List<StoreConfig> stores = mapper.readValue(storesJson, new TypeReference<>() {});

        OzonApiClient ozonClient = new OzonApiClient();
        GoogleSheetsRepository sheetsRepo = new GoogleSheetsRepository(sheetId, googleCredsJson);

        sheetsRepo.ensureHeaders();
        Set<String> existingPostings = sheetsRepo.getExistingPostingNumbers();
        System.out.println("已读取历史货件编号数量: " + existingPostings.size());

        String syncBatchTime = ZonedDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));

        List<OrderItemRecord> allNewItems = new ArrayList<>();

        for (StoreConfig store : stores) {
            System.out.println("开始同步店铺: " + store.name);
            List<OrderItemRecord> fetchedItems = ozonClient.fetchAwaitingPackagingItems(store, syncBatchTime);

            List<OrderItemRecord> newItems = fetchedItems.stream()
                    .filter(item -> !existingPostings.contains(item.postingNumber))
                    .toList();

            System.out.printf("店铺 [%s] 待备货商品行总数: %d，其中新增未登记: %d%n",
                    store.name, fetchedItems.size(), newItems.size());

            allNewItems.addAll(newItems);
        }

        if (allNewItems.isEmpty()) {
            System.out.println("本次同步无新增待备货订单，结束运行。");
            return;
        }

        sheetsRepo.saveNewOrderItems(allNewItems, syncBatchTime);
        System.out.println("同步完成！共写入新增商品明细行: " + allNewItems.size());
    }

    private static String getEnvOrThrow(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("未配置环境变量: " + key);
        }
        return val;
    }
}
