package com.erp.model;

import java.util.ArrayList;
import java.util.List;

public class OrderItemRecord {
    public String syncBatchTime;
    public String storeName;
    public String postingNumber;
    public String offerId;
    public int quantity;
    public String inProcessAt;
    public String shipmentDate;

    public String purchaseChannel = "";
    public String totalCost = "";
    public List<ProductLine> productLines = new ArrayList<>();

    public static class ProductLine {
        public String offerId;
        public int quantity;

        public ProductLine(String offerId, int quantity) {
            this.offerId = offerId;
            this.quantity = quantity;
        }
    }
}
