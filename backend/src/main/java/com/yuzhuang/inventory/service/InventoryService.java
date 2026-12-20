package com.yuzhuang.inventory.service;

import com.yuzhuang.inventory.entity.ProductSku;

import java.math.BigDecimal;

public interface InventoryService {
    ProductSku getSku(String tenantId, Long skuId);

    void deductStock(String tenantId, Long skuId, Integer quantity, BigDecimal price);

    void restoreStock(String tenantId, Long skuId, Integer quantity);
}
