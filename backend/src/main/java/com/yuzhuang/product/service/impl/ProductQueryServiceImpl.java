package com.yuzhuang.product.service.impl;

import com.yuzhuang.common.context.TenantContext;
import com.yuzhuang.common.enums.ResultCode;
import com.yuzhuang.common.exception.BusinessException;
import com.yuzhuang.inventory.entity.ProductSku;
import com.yuzhuang.inventory.mapper.ProductSkuMapper;
import com.yuzhuang.product.dto.ProductSkuResponse;
import com.yuzhuang.product.service.ProductQueryService;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 特产商品读接口服务实现。
 *
 * <p>查询语义与持久层 {@link ProductSkuMapper#selectAvailableList} 对齐：
 * 在售 = {@code status = 'ON_SALE'}，租户可见域 = 本租户 ∪ 全局（global）。
 * 展示信息只返回商品资料中实际登记的内容，没有图片来源时不填占位链接。
 */
@Service
public class ProductQueryServiceImpl implements ProductQueryService {

    /** 缺省租户标识（与 TenantContext / 契约缺省一致） */
    private static final String DEFAULT_TENANT_ID = "global";

    private final ProductSkuMapper productSkuMapper;

    public ProductQueryServiceImpl(ProductSkuMapper productSkuMapper) {
        this.productSkuMapper = productSkuMapper;
    }

    @Override
    public List<ProductSkuResponse> listAvailableProducts(String tenantId) {
        String effectiveTenant = normalizeTenantId(tenantId);
        return productSkuMapper.selectAvailableList(effectiveTenant).stream()
                .map(this::toResponse)
                .toList();
    }

    @Override
    public ProductSkuResponse getProductDetail(Long skuId) {
        if (skuId == null) {
            throw new BusinessException(ResultCode.PARAM_ERROR, "商品 ID 不能为空");
        }
        ProductSku sku = productSkuMapper.selectAvailable(TenantContext.getTenantId(), skuId);
        if (sku == null) {
            throw new BusinessException(ResultCode.NOT_FOUND, "商品不存在");
        }
        return toResponse(sku);
    }

    /** 租户规整：null/空白一律回退 {@code global}，并去除首尾空白。 */
    private String normalizeTenantId(String tenantId) {
        return (tenantId == null || tenantId.isBlank()) ? DEFAULT_TENANT_ID : tenantId.trim();
    }

    /** description 取已登记的 detail，未登记的图片保持为空。 */
    private ProductSkuResponse toResponse(ProductSku sku) {
        return ProductSkuResponse.builder()
                .id(sku.getId())
                .skuCode(sku.getSkuCode())
                .spuName(sku.getSpuName())
                .version(sku.getVersion())
                .price(sku.getPrice())
                .stock(sku.getStock())
                .status(sku.getStatus())
                .tenantId(sku.getTenantId())
                .category(sku.getCategory())
                .unit(sku.getUnit())
                .origin(sku.getOrigin())
                .detail(sku.getDetail())
                .description(sku.getDetail())
                .build();
    }
}
