package com.erp;

import com.erp.client.OzonApiClient;
import com.erp.model.OrderItemRecord;
import com.erp.model.StoreConfig;
import com.erp.storage.GoogleSheetsRepository;
import com.erp.storage.GoogleSheetsRepository.CostEntry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class MainApp {

    private static final ZoneId BEIJING_ZONE = ZoneId.of("Asia/Shanghai");

    public static void main(String[] args) {
        try {
            String storesJson = getRequiredEnv("OZON_STORES_JSON");
            String googleCredsJson = getRequiredEnv("GOOGLE_CREDENTIALS_JSON");
            String folderId = System.getenv("GOOGLE_DRIVE_FOLDER_ID");
            String costSheetName = System.getenv("COST_SHEET_NAME");package com.erp;

import com.erp.client.OzonApiClient;
import com.erp.model.OrderItemRecord;
import com.erp.model.StoreConfig;
import com.erp.storage.GoogleSheetsRepository;
import com.erp.storage.GoogleSheetsRepository.CostEntry;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class MainApp {

    private static final ZoneId BEIJING_ZONE = ZoneId.of("Asia/Shanghai");

    public static void main(String[] args) {
        try {
            String storesJson = getRequiredEnv("OZON_STORES_JSON");
            String googleCredsJson = getRequiredEnv("GOOGLE_CREDENTIALS_JSON");
            String folderId = System.getenv("GOOGLE_DRIVE_FOLDER_ID");
            String costSheetName = System.getenv("COST_SHEET_NAME");
            if (costSheetName == null || costSheetName.isBlank()) {
                costSheetName = "Ozon商品采购成本主表";
            }
            String costSheetId = System.getenv("COST_SHEET_ID");

            ObjectMapper mapper = new ObjectMapper();
            List<StoreConfig> stores = mapper.readValue(storesJson, new TypeReference<List<StoreConfig>>() {});
            if (stores == null || stores.isEmpty()) {
                throw new IllegalArgumentException("OZON_STORES_JSON 未配置任何店铺信息");
            }

            ZonedDateTime nowBeijing = ZonedDateTime.now(BEIJING_ZONE);
            String syncBatchTime = nowBeijing.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String monthTableName = "采购表_" + nowBeijing.format(DateTimeFormatter.ofPattern("yyyyMM"));
            String daySheetName = String.valueOf(nowBeijing.getDayOfMonth());

            System.out.printf("开始执行同步任务 | 北京时间: %s | 目标采购表: %s | 工作表: %s%n",
                    syncBatchTime, monthTableName, daySheetName);

            OzonApiClient ozonClient = new OzonApiClient();
            GoogleSheetsRepository sheetsRepo = new GoogleSheetsRepository(googleCredsJson);

            Map<String, CostEntry> costMap = sheetsRepo.loadCostMapping(costSheetName, costSheetId);

            String spreadsheetId = sheetsRepo.findMonthlySpreadsheetId(monthTableName, folderId);
            sheetsRepo.ensureDailySheetExists(spreadsheetId, daySheetName);

            Set<String> existingPostings = sheetsRepo.getAllMonthlyExistingPostings(spreadsheetId);
            System.out.println("本月采购表已存在货件数（跨全月工作表去重基准）: " + existingPostings.size());

            List<OrderItemRecord> allNewRecords = new ArrayList<>();
            int successStoreCount = 0;
            List<String> failedStores = new ArrayList<>();

            for (StoreConfig store : stores) {
                try {
                    List<OrderItemRecord> storeRecords = ozonClient.fetchAwaitingPackagingPostings(store, syncBatchTime);
                    System.out.printf("店铺 [%s] 拉取到 T/T-1 日待备货货件数: %d%n", store.name, storeRecords.size());

                    for (OrderItemRecord r : storeRecords) {
                        if (!existingPostings.contains(r.postingNumber)) {
                            fillCostOnly(r, costMap);
                            allNewRecords.add(r);
                            existingPostings.add(r.postingNumber);
                        }
                    }
                    successStoreCount++;
                } catch (Exception storeEx) {
                    failedStores.add(store.name + " (" + storeEx.getMessage() + ")");
                    System.err.printf("❌ 店铺 [%s] 同步异常（已跳过并继续其余店铺）: %s%n", store.name, storeEx.getMessage());
                }
            }

            if (!allNewRecords.isEmpty()) {
                sheetsRepo.saveDailyOrderDetails(spreadsheetId, daySheetName, allNewRecords);
                System.out.println("✅ 成功写入新增订单行数: " + allNewRecords.size());
            } else {
                System.out.println("本次无新增待备货订单需要写入（可能均已存在或暂无新单）。");
            }

            if (successStoreCount == 0 && !failedStores.isEmpty()) {
                throw new RuntimeException("所有店铺均同步失败，请检查 API 凭证！失败明细: " + String.join(" ; ", failedStores));
            }

            if (!failedStores.isEmpty()) {
                System.out.println("⚠️ 本次部分店铺同步失败，请检查对应 Key: " + String.join(" ; ", failedStores));
            }

        } catch (Exception e) {
            System.err.println("❌ 任务执行失败: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void fillCostOnly(OrderItemRecord record, Map<String, CostEntry> costMap) {
        record.purchaseChannel = "";

        if (costMap == null || costMap.isEmpty() || record.productLines == null || record.productLines.isEmpty()) {
            record.totalCost = "";
            return;
        }

        BigDecimal sumCost = BigDecimal.ZERO;
        boolean allMatched = true;
        boolean anyMatched = false;

        for (OrderItemRecord.ProductLine line : record.productLines) {
            CostEntry entry = matchCostEntry(line.offerId, costMap);
            if (entry != null && entry.unitCost != null) {
                anyMatched = true;
                sumCost = sumCost.add(entry.unitCost.multiply(BigDecimal.valueOf(line.quantity)));
            } else {
                allMatched = false;
            }
        }

        if (anyMatched && allMatched) {
            record.totalCost = sumCost.stripTrailingZeros().toPlainString();
        } else {
            record.totalCost = "";
        }
    }

    private static CostEntry matchCostEntry(String offerId, Map<String, CostEntry> costMap) {
        if (offerId == null || offerId.isBlank()) return null;
        String upper = offerId.trim().toUpperCase(Locale.ROOT);

        if (costMap.containsKey(upper)) {
            return costMap.get(upper);
        }

        CostEntry bestPrefixMatch = null;
        int longestKeyLen = -1;
        for (Map.Entry<String, CostEntry> e : costMap.entrySet()) {
            String key = e.getKey();
            if (upper.startsWith(key + "-") || upper.startsWith(key + "_") || upper.equals(key)) {
                if (key.length() > longestKeyLen) {
                    longestKeyLen = key.length();
                    bestPrefixMatch = e.getValue();
                }
            }
        }
        return bestPrefixMatch;
    }

    private static String getRequiredEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("缺少必要的环境变量: " + key);
        }
        return val;
    }
}
            if (costSheetName == null || costSheetName.isBlank()) {
                costSheetName = "Ozon商品采购成本主表";
            }
            String costSheetId = System.getenv("COST_SHEET_ID");

            ObjectMapper mapper = new ObjectMapper();
            List<StoreConfig> stores = mapper.readValue(storesJson, new TypeReference<List<StoreConfig>>() {});
            if (stores == null || stores.isEmpty()) {
                throw new IllegalArgumentException("OZON_STORES_JSON 未配置任何店铺信息");
            }

            ZonedDateTime nowBeijing = ZonedDateTime.now(BEIJING_ZONE);
            String syncBatchTime = nowBeijing.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            String monthTableName = "采购表_" + nowBeijing.format(DateTimeFormatter.ofPattern("yyyyMM"));
            String daySheetName = String.valueOf(nowBeijing.getDayOfMonth());

            System.out.printf("开始执行同步任务 | 北京时间: %s | 目标采购表: %s | 工作表: %s%n",
                    syncBatchTime, monthTableName, daySheetName);

            OzonApiClient ozonClient = new OzonApiClient();
            GoogleSheetsRepository sheetsRepo = new GoogleSheetsRepository(googleCredsJson);

            Map<String, CostEntry> costMap = sheetsRepo.loadCostMapping(costSheetName, costSheetId);

            String spreadsheetId = sheetsRepo.findMonthlySpreadsheetId(monthTableName, folderId);
            sheetsRepo.ensureDailySheetExists(spreadsheetId, daySheetName);

            Set<String> existingPostings = sheetsRepo.getAllMonthlyExistingPostings(spreadsheetId);
            System.out.println("本月采购表已存在货件数（跨全月工作表去重基准）: " + existingPostings.size());

            List<OrderItemRecord> allNewRecords = new ArrayList<>();
            int successStoreCount = 0;
            List<String> failedStores = new ArrayList<>();

            for (StoreConfig store : stores) {
                try {
                    List<OrderItemRecord> storeRecords = ozonClient.fetchAwaitingPackagingPostings(store, syncBatchTime);
                    System.out.printf("店铺 [%s] 拉取到 T/T-1 日待备货货件数: %d%n", store.name, storeRecords.size());

                    for (OrderItemRecord r : storeRecords) {
                        if (!existingPostings.contains(r.postingNumber)) {
                            fillCostAndChannel(r, costMap);
                            allNewRecords.add(r);
                            existingPostings.add(r.postingNumber);
                        }
                    }
                    successStoreCount++;
                } catch (Exception storeEx) {
                    failedStores.add(store.name + " (" + storeEx.getMessage() + ")");
                    System.err.printf("❌ 店铺 [%s] 同步异常（已跳过并继续其余店铺）: %s%n", store.name, storeEx.getMessage());
                }
            }

            if (!allNewRecords.isEmpty()) {
                sheetsRepo.saveDailyOrderDetails(spreadsheetId, daySheetName, allNewRecords);
                System.out.println("✅ 成功写入新增订单行数: " + allNewRecords.size());
            } else {
                System.out.println("本次无新增待备货订单需要写入（可能均已存在或暂无新单）。");
            }

            if (successStoreCount == 0 && !failedStores.isEmpty()) {
                throw new RuntimeException("所有店铺均同步失败，请检查 API 凭证！失败明细: " + String.join(" ; ", failedStores));
            }

            if (!failedStores.isEmpty()) {
                System.out.println("⚠️ 本次部分店铺同步失败，请检查对应 Key: " + String.join(" ; ", failedStores));
            }

        } catch (Exception e) {
            System.err.println("❌ 任务执行失败: " + e.getMessage());
            e.printStackTrace();
            System.exit(1);
        }
    }

    private static void fillCostAndChannel(OrderItemRecord record, Map<String, CostEntry> costMap) {
        if (costMap == null || costMap.isEmpty() || record.productLines == null || record.productLines.isEmpty()) {
            record.purchaseChannel = "";
            record.totalCost = "";
            return;
        }

        Set<String> channels = new LinkedHashSet<>();
        BigDecimal sumCost = BigDecimal.ZERO;
        boolean allMatched = true;
        boolean anyMatched = false;

        for (OrderItemRecord.ProductLine line : record.productLines) {
            CostEntry entry = matchCostEntry(line.offerId, costMap);
            if (entry != null) {
                anyMatched = true;
                if (entry.channel != null && !entry.channel.isBlank()) {
                    channels.add(entry.channel);
                }
                if (entry.unitCost != null) {
                    sumCost = sumCost.add(entry.unitCost.multiply(BigDecimal.valueOf(line.quantity)));
                } else {
                    allMatched = false;
                }
            } else {
                allMatched = false;
            }
        }

        record.purchaseChannel = String.join(" / ", channels);
        if (anyMatched && allMatched) {
            record.totalCost = sumCost.stripTrailingZeros().toPlainString();
        } else {
            record.totalCost = "";
        }
    }

    private static CostEntry matchCostEntry(String offerId, Map<String, CostEntry> costMap) {
        if (offerId == null || offerId.isBlank()) return null;
        String upper = offerId.trim().toUpperCase(Locale.ROOT);

        if (costMap.containsKey(upper)) {
            return costMap.get(upper);
        }

        CostEntry bestPrefixMatch = null;
        int longestKeyLen = -1;
        for (Map.Entry<String, CostEntry> e : costMap.entrySet()) {
            String key = e.getKey();
            if (upper.startsWith(key + "-") || upper.startsWith(key + "_") || upper.equals(key)) {
                if (key.length() > longestKeyLen) {
                    longestKeyLen = key.length();
                    bestPrefixMatch = e.getValue();
                }
            }
        }
        return bestPrefixMatch;
    }

    private static String getRequiredEnv(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("缺少必要的环境变量: " + key);
        }
        return val;
    }
}
