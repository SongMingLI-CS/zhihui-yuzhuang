package com.yuzhuang.inventory.service.impl;

import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.inventory.entity.ProductSku;
import com.yuzhuang.inventory.mapper.ProductSkuMapper;
import com.yuzhuang.inventory.service.InventoryService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 库存领域服务实现。
 *
 * <p>注意：{@link #deductStock} 刻意<b>不</b>开启独立事务，
 * 从而加入调用方（下单 @Transactional）事务；一旦订单落库失败，
 * 扣减随整体回滚，杜绝"扣了库存却没单"的资损。
 */
@Service
public class InventoryServiceImpl implements InventoryService {

    private final ProductSkuMapper productSkuMapper;

    public InventoryServiceImpl(ProductSkuMapper productSkuMapper) {
        this.productSkuMapper = productSkuMapper;
    }

    @Override
    public ProductSku getSku(String tenantId, Long skuId) {
        return productSkuMapper.selectAvailable(tenantId, skuId);
    }

    @Override
    public void deductStock(String tenantId, Long skuId, Integer quantity, BigDecimal price) {
        if (productSkuMapper.decreaseStockCas(tenantId, skuId, quantity, price) != 1) {
            ProductSku current = getSku(tenantId, skuId);
            if (current == null) {
                throw new BusinessException(ResultCode.NOT_FOUND, "商品已不可用");
            }
            if (current.getPrice().compareTo(price) != 0) {
                throw new BusinessException(ResultCode.PRICE_CHANGED);
            }
            throw new BusinessException(ResultCode.INVENTORY_STOCK_OUT);
        }
    }

    @Override
    public void restoreStock(String tenantId, Long skuId, Integer quantity) {
        if (productSkuMapper.restoreStock(tenantId, skuId, quantity) != 1) {
            throw new BusinessException(ResultCode.ORDER_STATE_CONFLICT, "库存回补未完成，已中止关单");
        }
    }
}
