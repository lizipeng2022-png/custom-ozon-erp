package com.erp.client;

import com.erp.model.OrderItemRecord;
import com.erp.model.StoreConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

public class OzonApiClient {

    private static final String FBS_UNFULFILLED_V4_URL = "https://api-seller.ozon.ru/v4/posting/fbs/unfulfilled/list";
    private static final ZoneId BEIJING_ZONE = ZoneId.of("Asia/Shanghai");
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    public List<OrderItemRecord> fetchAwaitingPackagingPostings(StoreConfig store, String syncBatchTime) throws Exception {
        List<OrderItemRecord> records = new ArrayList<>();
        int limit = 100;
        String cursor = "";
        boolean hasMore = true;

        LocalDate todayBeijing = LocalDate.now(BEIJING_ZONE);
        LocalDate yesterdayBeijing = todayBeijing.minusDays(1);

        String cutoffFrom = Instant.now().minus(7, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
        String cutoffTo = Instant.now().plus(20, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();

        int skippedOlderCount = 0;

        while (hasMore) {
            Map<String, Object> filter = new HashMap<>();
            filter.put("cutoff_from", cutoffFrom);
            filter.put("cutoff_to", cutoffTo);
            filter.put("statuses", List.of("awaiting_packaging"));

            Map<String, Object> with = new HashMap<>();
            with.put("analytics_data", false);
            with.put("barcodes", false);
            with.put("financial_data", false);
            with.put("legal_info", false);

            Map<String, Object> payload = new HashMap<>();
            payload.put("sort_dir", "asc");
            payload.put("filter", filter);
            payload.put("limit", limit);
            payload.put("cursor", cursor);
            payload.put("with", with);

            String requestBody = mapper.writeValueAsString(payload);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(FBS_UNFULFILLED_V4_URL))
                    .header("Client-Id", store.clientId.trim())
                    .header("Api-Key", store.apiKey.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new RuntimeException(String.format(
                        "店铺 [%s] API 请求异常 (HTTP %d) | 请求体: %s | 响应体: %s",
                        store.name, response.statusCode(), requestBody, response.body()
                ));
            }

            JsonNode root = mapper.readTree(response.body());
            JsonNode result = root.path("result");
            JsonNode postings = result.has("postings") ? result.path("postings") : root.path("postings");

            int batchCount = 0;
            if (postings.isArray()) {
                for (JsonNode posting : postings) {
                    batchCount++;
                    String postingNumber = posting.path("posting_number").asText();
                    String inProcessAtRaw = posting.path("in_process_at").asText();

                    if (!isTodayOrYesterdayBeijing(inProcessAtRaw, todayBeijing, yesterdayBeijing)) {
                        skippedOlderCount++;
                        continue;
                    }

                    String inProcessAt = formatUtcToBeijing(inProcessAtRaw);
                    String shipmentDate = formatUtcToBeijing(posting.path("shipment_date").asText());

                    List<String> productDisplayLines = new ArrayList<>();
                    List<OrderItemRecord.ProductLine> structuredLines = new ArrayList<>();
                    int totalQty = 0;

                    for (JsonNode prod : posting.path("products")) {
                        String offerId = prod.path("offer_id").asText().trim();
                        int qty = prod.path("quantity").asInt(1);
                        totalQty += qty;
                        productDisplayLines.add(qty + "个 " + offerId);
                        structuredLines.add(new OrderItemRecord.ProductLine(offerId, qty));
                    }

                    OrderItemRecord item = new OrderItemRecord();
                    item.syncBatchTime = syncBatchTime;
                    item.storeName = store.name;
                    item.postingNumber = postingNumber;
                    item.offerId = String.join("\n", productDisplayLines);
                    item.quantity = totalQty;
                    item.inProcessAt = inProcessAt;
                    item.shipmentDate = shipmentDate;
                    item.productLines = structuredLines;
                    records.add(item);
                }
            }

            String nextCursor = result.has("cursor")
                    ? result.path("cursor").asText("")
                    : root.path("cursor").asText("");

            if (nextCursor != null && !nextCursor.isBlank() && !nextCursor.equals(cursor) && batchCount > 0) {
                cursor = nextCursor;
            } else {
                hasMore = false;
            }
        }

        System.out.printf("店铺 [%s] 过滤掉非 T/T-1 日接收的订单数: %d，保留 T/T-1 日订单数: %d%n",
                store.name, skippedOlderCount, records.size());
        return records;
    }

    private boolean isTodayOrYesterdayBeijing(String isoTime, LocalDate todayBeijing, LocalDate yesterdayBeijing) {
        if (isoTime == null || isoTime.isBlank()) return false;
        try {
            LocalDate orderDateBeijing = Instant.parse(isoTime).atZone(BEIJING_ZONE).toLocalDate();
            return orderDateBeijing.equals(todayBeijing) || orderDateBeijing.equals(yesterdayBeijing);
        } catch (Exception e) {
            return false;
        }
    }

    private String formatUtcToBeijing(String isoTime) {
        if (isoTime == null || isoTime.isBlank()) return "";
        try {
            return Instant.parse(isoTime)
                    .atZone(BEIJING_ZONE)
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        } catch (Exception e) {
            return isoTime;
        }
    }
}
