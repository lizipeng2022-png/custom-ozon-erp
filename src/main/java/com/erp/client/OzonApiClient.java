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

    private static final String ROLES_URL = "https://api-seller.ozon.ru/v1/roles";
    private static final String FBS_UNFULFILLED_V3_URL = "https://api-seller.ozon.ru/v3/posting/fbs/unfulfilled/list";
    private static final String FBS_LIST_V3_URL = "https://api-seller.ozon.ru/v3/posting/fbs/list";
    private static final String FBS_LIST_V2_URL = "https://api-seller.ozon.ru/v2/posting/fbs/list";

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    public List<OrderItemRecord> fetchAwaitingPackagingPostings(StoreConfig store, String syncBatchTime) throws Exception {
        checkApiKeyRoles(store);

        List<String> candidateUrls = List.of(
                FBS_UNFULFILLED_V3_URL,
                FBS_LIST_V3_URL,
                FBS_LIST_V2_URL
        );

        for (String url : candidateUrls) {
            try {
                System.out.printf("店铺 [%s] 正在尝试接口: %s%n", store.name, url);
                return fetchByUrl(url, store, syncBatchTime);
            } catch (EndpointNotFoundException e) {
                System.out.printf("店铺 [%s] 接口 %s 返回 404，自动尝试下一个兼容接口...%n", store.name, url);
            }
        }
        throw new RuntimeException("店铺 [" + store.name + "] 所有 FBS 订单接口均返回 404，请确认 Ozon 后台该 API 密钥已勾选【订单 / Posting FBS】权限！");
    }

    private void checkApiKeyRoles(StoreConfig store) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(ROLES_URL))
                    .header("Client-Id", store.clientId.trim())
                    .header("Api-Key", store.apiKey.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            System.out.printf("店铺 [%s] 密钥角色检查 (HTTP %d): %s%n", store.name, response.statusCode(), response.body());
        } catch (Exception e) {
            System.out.printf("店铺 [%s] 密钥角色检查跳过: %s%n", store.name, e.getMessage());
        }
    }

    private List<OrderItemRecord> fetchByUrl(String apiUrl, StoreConfig store, String syncBatchTime) throws Exception {
        List<OrderItemRecord> records = new ArrayList<>();
        int limit = 1000;
        int offset = 0;
        boolean hasNext = true;

        String since = Instant.now().minus(30, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
        String to = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();

        while (hasNext) {
            Map<String, Object> filter = new HashMap<>();
            if (apiUrl.contains("unfulfilled")) {
                filter.put("cutoff_from", since);
                filter.put("cutoff_to", to);
                filter.put("status", "awaiting_packaging");
            } else {
                filter.put("since", since);
                filter.put("to", to);
                filter.put("status", "awaiting_packaging");
            }

            Map<String, Object> payload = new HashMap<>();
            payload.put("dir", "ASC");
            payload.put("filter", filter);
            payload.put("limit", limit);
            payload.put("offset", offset);
            payload.put("with", Map.of("analytics_data", false, "financial_data", false));

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(apiUrl))
                    .header("Client-Id", store.clientId.trim())
                    .header("Api-Key", store.apiKey.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                throw new EndpointNotFoundException("404 Not Found: " + apiUrl);
            }
            if (response.statusCode() != 200) {
                throw new RuntimeException(String.format(
                        "店铺 [%s] API 请求异常 (HTTP %d): %s",
                        store.name, response.statusCode(), response.body()
                ));
            }

            JsonNode root = mapper.readTree(response.body());
            JsonNode result = root.path("result");
            JsonNode postings = result.isArray() ? result : result.path("postings");

            for (JsonNode posting : postings) {
                String postingNumber = posting.path("posting_number").asText();
                String inProcessAt = formatUtcToBeijing(posting.path("in_process_at").asText());
                String shipmentDate = formatUtcToBeijing(posting.path("shipment_date").asText());

                List<String> productLines = new ArrayList<>();
                int totalQty = 0;
                for (JsonNode prod : posting.path("products")) {
                    String offerId = prod.path("offer_id").asText();
                    int qty = prod.path("quantity").asInt(1);
                    totalQty += qty;
                    productLines.add(qty + "个 " + offerId);
                }

                OrderItemRecord item = new OrderItemRecord();
                item.syncBatchTime = syncBatchTime;
                item.storeName = store.name;
                item.postingNumber = postingNumber;
                item.offerId = String.join("\n", productLines);
                item.quantity = totalQty;
                item.inProcessAt = inProcessAt;
                item.shipmentDate = shipmentDate;
                records.add(item);
            }

            hasNext = !result.isArray() && result.path("has_next").asBoolean(false);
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

    private static class EndpointNotFoundException extends RuntimeException {
        public EndpointNotFoundException(String message) {
            super(message);
        }
    }
}
