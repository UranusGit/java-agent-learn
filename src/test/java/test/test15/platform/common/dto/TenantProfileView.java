package test.test15.platform.common.dto;

import test.test15.platform.common.entity.TenantProfileEntity;

import java.math.BigDecimal;

public record TenantProfileView(String tenantId, String name, String plan, int rpm,
                                String rateAlgo, BigDecimal budgetLine, String status) {
    public static TenantProfileView from(TenantProfileEntity e) {
        return new TenantProfileView(e.getTenantId(), e.getName(), e.getPlan(), e.getRpm(),
                e.getRateAlgo(), e.getBudgetLine(), e.getStatus());
    }
}
