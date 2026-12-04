package com.erp.client;

import com.erp.model.OrderItemRecord;
import com.erp.model.StoreConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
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
package com.erp.client;

import com.erp.model.OrderItemRecord;
import com.erp.model.StoreConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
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

        String cutoffFrom = Instant.now().minus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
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
                        if (qty == 1) {
                            productDisplayLines.add(offerId);
                        } else {
                            productDisplayLines.add(qty + "个 " + offerId);
                        }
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

    // ================= 利润表生成专用接口扩展 =================

    public static class PostingStatusInfo {
        public String status;
        public String substatus;
        public String deliveredAt;
    }

    public static class FinanceOperationItem {
        public String operationDate;
        public String operationType;
        public String operationTypeName;
        public BigDecimal accrualsForSale;
        public BigDecimal saleCommission;
        public BigDecimal deliveryCharge;
        public BigDecimal returnDeliveryCharge;
        public BigDecimal amount;
        public String currencyCode;
        public List<ServiceFeeItem> services = new ArrayList<>();
    }

    public static class ServiceFeeItem {
        public String name;
        public BigDecimal price;
    }

    public PostingStatusInfo fetchPostingStatus(StoreConfig store, String postingNumber) throws Exception {
        String url = "https://api-seller.ozon.ru/v3/posting/fbs/get";
        Map<String, Object> with = new HashMap<>();
        with.put("analytics_data", false);
        with.put("barcodes", false);
        with.put("financial_data", false);

        Map<String, Object> payload = new HashMap<>();
        payload.put("posting_number", postingNumber);
        payload.put("with", with);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Client-Id", store.clientId.trim())
                .header("Api-Key", store.apiKey.trim())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        PostingStatusInfo info = new PostingStatusInfo();
        if (response.statusCode() != 200) {
            info.status = "unknown(HTTP " + response.statusCode() + ")";
            return info;
        }
        JsonNode result = mapper.readTree(response.body()).path("result");
        info.status = result.path("status").asText("unknown");
        info.substatus = result.path("substatus").asText("");
        info.deliveredAt = formatUtcToBeijing(result.path("delivering_date").asText(""));
        return info;
    }

    public List<FinanceOperationItem> fetchFinanceTransactionsByPosting(StoreConfig store, String postingNumber) throws Exception {
        String url = "https://api-seller.ozon.ru/v3/finance/transaction/list";
        List<FinanceOperationItem> operations = new ArrayList<>();
        int page = 1;
        int pageSize = 1000;

        while (true) {
            Map<String, Object> filter = new HashMap<>();
            filter.put("posting_number", postingNumber);
            filter.put("transaction_type", "all");

            Map<String, Object> payload = new HashMap<>();
            payload.put("filter", filter);
            payload.put("page", page);
            payload.put("page_size", pageSize);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Client-Id", store.clientId.trim())
                    .header("Api-Key", store.apiKey.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new RuntimeException(String.format(
                        "店铺 [%s] 查询货件 [%s] 财务明细异常 (HTTP %d): %s",
                        store.name, postingNumber, response.statusCode(), response.body()
                ));
            }

            JsonNode result = mapper.readTree(response.body()).path("result");
            JsonNode opsNode = result.path("operations");
            if (!opsNode.isArray() || opsNode.isEmpty()) {
                break;
            }

            for (JsonNode op : opsNode) {
                FinanceOperationItem item = new FinanceOperationItem();
                item.operationDate = formatUtcToBeijing(op.path("operation_date").asText(""));
                item.operationType = op.path("operation_type").asText("");
                item.operationTypeName = op.path("operation_type_name").asText("");
                item.accrualsForSale = decimalOrZero(op.path("accruals_for_sale"));
                item.saleCommission = decimalOrZero(op.path("sale_commission"));
                item.deliveryCharge = decimalOrZero(op.path("delivery_charge"));
                item.returnDeliveryCharge = decimalOrZero(op.path("return_delivery_charge"));
                item.amount = decimalOrZero(op.path("amount"));
                item.currencyCode = op.path("currency_code").asText("CNY");

                JsonNode servicesNode = op.path("services");
                if (servicesNode.isArray()) {
                    for (JsonNode srv : servicesNode) {
                        ServiceFeeItem fee = new ServiceFeeItem();
                        fee.name = srv.path("name").asText("其他平台服务费");
                        fee.price = decimalOrZero(srv.path("price"));
                        if (fee.price.compareTo(BigDecimal.ZERO) != 0) {
                            item.services.add(fee);
                        }
                    }
                }
                operations.add(item);
            }

            int pageCount = result.path("page_count").asInt(1);
            if (page >= pageCount) {
                break;
            }
            page++;
        }
        return operations;
    }

    private BigDecimal decimalOrZero(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(node.asText("0"));
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }
}
    public List<OrderItemRecord> fetchAwaitingPackagingPostings(StoreConfig store, String syncBatchTime) throws Exception {
        List<OrderItemRecord> records = new ArrayList<>();
        int limit = 100;
        String cursor = "";
        boolean hasMore = true;

        LocalDate todayBeijing = LocalDate.now(BEIJING_ZONE);
        LocalDate yesterdayBeijing = todayBeijing.minusDays(1);

        String cutoffFrom = Instant.now().minus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS).toString();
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

    // ================= 利润表生成专用接口扩展 =================

    public static class PostingStatusInfo {
        public String status;
        public String substatus;
        public String deliveredAt;
    }

    public static class FinanceOperationItem {
        public String operationDate;
        public String operationType;
        public String operationTypeName;
        public BigDecimal accrualsForSale;
        public BigDecimal saleCommission;
        public BigDecimal deliveryCharge;
        public BigDecimal returnDeliveryCharge;
        public BigDecimal amount;
        public String currencyCode;
        public List<ServiceFeeItem> services = new ArrayList<>();
    }

    public static class ServiceFeeItem {
        public String name;
        public BigDecimal price;
    }

    public PostingStatusInfo fetchPostingStatus(StoreConfig store, String postingNumber) throws Exception {
        String url = "https://api-seller.ozon.ru/v3/posting/fbs/get";
        Map<String, Object> with = new HashMap<>();
        with.put("analytics_data", false);
        with.put("barcodes", false);
        with.put("financial_data", false);

        Map<String, Object> payload = new HashMap<>();
        payload.put("posting_number", postingNumber);
        payload.put("with", with);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Client-Id", store.clientId.trim())
                .header("Api-Key", store.apiKey.trim())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        PostingStatusInfo info = new PostingStatusInfo();
        if (response.statusCode() != 200) {
            info.status = "unknown(HTTP " + response.statusCode() + ")";
            return info;
        }
        JsonNode result = mapper.readTree(response.body()).path("result");
        info.status = result.path("status").asText("unknown");
        info.substatus = result.path("substatus").asText("");
        info.deliveredAt = formatUtcToBeijing(result.path("delivering_date").asText(""));
        return info;
    }

    public List<FinanceOperationItem> fetchFinanceTransactionsByPosting(StoreConfig store, String postingNumber) throws Exception {
        String url = "https://api-seller.ozon.ru/v3/finance/transaction/list";
        List<FinanceOperationItem> operations = new ArrayList<>();
        int page = 1;
        int pageSize = 1000;

        while (true) {
            Map<String, Object> filter = new HashMap<>();
            filter.put("posting_number", postingNumber);
            filter.put("transaction_type", "all");

            Map<String, Object> payload = new HashMap<>();
            payload.put("filter", filter);
            payload.put("page", page);
            payload.put("page_size", pageSize);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Client-Id", store.clientId.trim())
                    .header("Api-Key", store.apiKey.trim())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload)))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new RuntimeException(String.format(
                        "店铺 [%s] 查询货件 [%s] 财务明细异常 (HTTP %d): %s",
                        store.name, postingNumber, response.statusCode(), response.body()
                ));
            }

            JsonNode result = mapper.readTree(response.body()).path("result");
            JsonNode opsNode = result.path("operations");
            if (!opsNode.isArray() || opsNode.isEmpty()) {
                break;
            }

            for (JsonNode op : opsNode) {
                FinanceOperationItem item = new FinanceOperationItem();
                item.operationDate = formatUtcToBeijing(op.path("operation_date").asText(""));
                item.operationType = op.path("operation_type").asText("");
                item.operationTypeName = op.path("operation_type_name").asText("");
                item.accrualsForSale = decimalOrZero(op.path("accruals_for_sale"));
                item.saleCommission = decimalOrZero(op.path("sale_commission"));
                item.deliveryCharge = decimalOrZero(op.path("delivery_charge"));
                item.returnDeliveryCharge = decimalOrZero(op.path("return_delivery_charge"));
                item.amount = decimalOrZero(op.path("amount"));
                item.currencyCode = op.path("currency_code").asText("CNY");

                JsonNode servicesNode = op.path("services");
                if (servicesNode.isArray()) {
                    for (JsonNode srv : servicesNode) {
                        ServiceFeeItem fee = new ServiceFeeItem();
                        fee.name = srv.path("name").asText("其他平台服务费");
                        fee.price = decimalOrZero(srv.path("price"));
                        if (fee.price.compareTo(BigDecimal.ZERO) != 0) {
                            item.services.add(fee);
                        }
                    }
                }
                operations.add(item);
            }

            int pageCount = result.path("page_count").asInt(1);
            if (page >= pageCount) {
                break;
            }
            page++;
        }
        return operations;
    }

    private BigDecimal decimalOrZero(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(node.asText("0"));
        } catch (Exception e) {
            return BigDecimal.ZERO;
        }
    }
}
