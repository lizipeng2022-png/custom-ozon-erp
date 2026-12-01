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

    private static final String DEFAULT_COST_SHEET_NAME = "Ozon商品采购成本主表";

    public static void main(String[] args) throws Exception {
        String storesJson = getEnvOrThrow("OZON_STORES_JSON");
        String googleCredsJson = getEnvOrThrow("GOOGLE_CREDENTIALS_JSON");
        String driveFolderId = System.getenv("GOOGLE_DRIVE_FOLDER_ID");
        String explicitCostSheetId = System.getenv("GOOGLE_COST_SHEET_ID");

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

        Map<String, CostEntry> costMap = sheetsRepo.loadCostMapping(DEFAULT_COST_SHEET_NAME, explicitCostSheetId);

        String monthlySpreadsheetId = sheetsRepo.findMonthlySpreadsheetId(monthTableName, driveFolderId);
        sheetsRepo.ensureDailySheetExists(monthlySpreadsheetId, daySheetName);

        Set<String> existingPostings = sheetsRepo.getAllMonthlyExistingPostings(monthlySpreadsheetId);
        System.out.println("本月已登记历史货件总数: " + existingPostings.size());

        List<OrderItemRecord> allNewPostings = new ArrayList<>();
        Set<String> missingCostOfferIds = new TreeSet<>();

        for (StoreConfig store : stores) {
            try {
                System.out.println("正在拉取店铺: " + store.name);
                List<OrderItemRecord> fetched = ozonClient.fetchAwaitingPackagingPostings(store, syncDateTime);

                List<OrderItemRecord> newOnes = new ArrayList<>();
                for (OrderItemRecord item : fetched) {
                    if (existingPostings.add(item.postingNumber)) {
                        enrichWithCost(item, costMap, missingCostOfferIds);
                        newOnes.add(item);
                    }
                }

                System.out.printf("店铺 [%s] 待备货货件总数: %d，其中新增未登记: %d%n",
                        store.name, fetched.size(), newOnes.size());

                allNewPostings.addAll(newOnes);
            } catch (Exception e) {
                System.err.printf("❌ 店铺 [%s] 同步异常（已跳过并继续其余店铺）: %s%n", store.name, e.getMessage());
            }
        }

        if (!missingCostOfferIds.isEmpty()) {
            System.out.println("⚠️ 以下新货号在《" + DEFAULT_COST_SHEET_NAME + "》中未找到价格规则，成本列已留空，请及时补充:");
            missingCostOfferIds.forEach(id -> System.out.println("   - " + id));
        }

        if (allNewPostings.isEmpty()) {
            System.out.println("本次同步没有新增的等待备货订单。");
            return;
        }

        sheetsRepo.saveDailyOrderDetails(monthlySpreadsheetId, daySheetName, allNewPostings);
        System.out.println("✅ 同步完成！已写入日工作表 [" + daySheetName + "] 新增货件数: " + allNewPostings.size());
    }

    private static void enrichWithCost(OrderItemRecord item, Map<String, CostEntry> costMap, Set<String> missingCostOfferIds) {
        if (costMap == null || costMap.isEmpty() || item.productLines == null || item.productLines.isEmpty()) {
            return;
        }

        Set<String> channels = new LinkedHashSet<>();
        BigDecimal sumCost = BigDecimal.ZERO;
        boolean allUnitPricesFound = true;

        for (OrderItemRecord.ProductLine line : item.productLines) {
            CostEntry matched = findBestCostEntry(line.offerId, costMap);
            if (matched == null) {
                missingCostOfferIds.add(line.offerId);
                allUnitPricesFound = false;
                continue;
            }
            if (matched.channel != null && !matched.channel.isBlank()) {
                channels.add(matched.channel);
            }
            if (matched.unitCost != null) {
                sumCost = sumCost.add(matched.unitCost.multiply(BigDecimal.valueOf(line.quantity)));
            } else {
                allUnitPricesFound = false;
            }
        }

        item.purchaseChannel = String.join(" / ", channels);
        if (allUnitPricesFound && sumCost.compareTo(BigDecimal.ZERO) > 0) {
            item.totalCost = sumCost.stripTrailingZeros().toPlainString();
        }
    }

    private static CostEntry findBestCostEntry(String offerId, Map<String, CostEntry> costMap) {
        if (offerId == null || offerId.isBlank()) return null;
        String normalized = offerId.trim().toUpperCase(Locale.ROOT);

        CostEntry exact = costMap.get(normalized);
        if (exact != null) {
            return exact;
        }

        CostEntry bestPrefixMatch = null;
        int longestPrefixLen = -1;
        for (Map.Entry<String, CostEntry> entry : costMap.entrySet()) {
            String prefix = entry.getKey();
            if (normalized.startsWith(prefix) && prefix.length() > longestPrefixLen) {
                if (normalized.length() > prefix.length()) {
                    char nextChar = normalized.charAt(prefix.length());
                    if (nextChar == '-' || nextChar == '_' || nextChar == ' ') {
                        longestPrefixLen = prefix.length();
                        bestPrefixMatch = entry.getValue();
                    }
                }
            }
        }
        return bestPrefixMatch;
    }

    private static String getEnvOrThrow(String key) {
        String val = System.getenv(key);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("未配置环境变量: " + key);
        }
        return val;
    }
}
