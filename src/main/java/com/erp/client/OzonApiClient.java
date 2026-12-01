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
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

public class OzonApiClient {

    private static final String FBS_LIST_URL = "https://api-seller.ozon.ru/v3/posting/fbs/list";
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    public List<OrderItemRecord> fetchAwaitingPackagingItems(StoreConfig store, String syncBatchTime) throws Exception {
        List<OrderItemRecord> records = new ArrayList<>();
        int limit = 1000;
        int offset = 0;
        boolean hasNext = true;

        String since = Instant.now().minus(30, ChronoUnit.DAYS).toString();
        String to = Instant.now().plus(1, ChronoUnit.DAYS).toString();

        while (hasNext) {
            Map<String, Object> filter = new HashMap<>();
            filter.put("since", since);
            filter.put("to", to);
            filter.put("status", "awaiting_packaging");

            Map<String, Object> payload = new HashMap<>();
            payload.put("dir", "ASC");
            payload.put("filter", filter);
            payload.put("limit", limit);
            payload.put("offset", offset);
            payload.put("with", Map.of("analytics_data", false, "financial_data", false));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(FBS_LIST_URL))
                    .header("Client-Id", store.clientId)
                    .header("Api-Key", store.apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new RuntimeException(String.format(
                        "店铺 [%s] API 请求异常 (HTTP %d): %s",
                        store.name, response.statusCode(), response.body()
                ));
            }

            JsonNode root = mapper.readTree(response.body());
            JsonNode result = root.path("result");
            JsonNode postings = result.path("postings");

            for (JsonNode posting : postings) {
                String postingNumber = posting.path("posting_number").asText();
                String inProcessAt = formatUtcToBeijing(posting.path("in_process_at").asText());
                String shipmentDate = formatUtcToBeijing(posting.path("shipment_date").asText());
                String warehouseName = posting.path("delivery_method").path("warehouse").asText("");
                String deliveryMethod = posting.path("delivery_method").path("name").asText("");

                for (JsonNode prod : posting.path("products")) {
                    OrderItemRecord item = new OrderItemRecord();
                    item.syncBatchTime = syncBatchTime;
                    item.storeName = store.name;
                    item.postingNumber = postingNumber;
                    item.offerId = prod.path("offer_id").asText();
                    item.quantity = prod.path("quantity").asInt(1);
                    item.shipmentDate = shipmentDate;
                    item.inProcessAt = inProcessAt;
                    item.warehouseName = warehouseName;
                    item.deliveryMethod = deliveryMethod;
                    item.price = prod.path("price").asText("");
                    item.sku = prod.path("sku").asText("");
                    item.productName = prod.path("name").asText("");
                    records.add(item);
                }
            }

            hasNext = result.path("has_next").asBoolean(false);
            offset += limit;
        }
        return records;
    }

    private String formatUtcToBeijing(String isoTime) {
        if (isoTime == null || isoTime.isBlank()) return "";
        try {
            return Instant.parse(isoTime)
                    .atZone(ZoneId.of("Asia/Shanghai"))
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        } catch (Exception e) {
            return isoTime;
        }
    }
}
