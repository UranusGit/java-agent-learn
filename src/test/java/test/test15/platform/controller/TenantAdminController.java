package test.test15.platform.controller;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import test.test15.platform.common.dto.QuotaDecision;
import test.test15.platform.common.dto.TenantProfileView;
import test.test15.platform.service.RateLimitService;
import test.test15.platform.service.TenantProfileService;

import java.util.List;

/**
 * 租户管理
 */
@RestController
@RequestMapping("/test15/tenant")
public class TenantAdminController {
    private final TenantProfileService profiles;
    private final RateLimitService limits;

    public TenantAdminController(TenantProfileService profiles, RateLimitService limits) {
        this.profiles = profiles;
        this.limits = limits;
    }

    /**
     * 建档
     */
    @PostMapping("/init")
    public Mono<String> init(@RequestParam String tenantId,
                             @RequestParam String plan,
                             @RequestParam int rpm,
                             @RequestParam String rateAlgo) {
        return profiles.initProfile(tenantId, plan, rpm, rateAlgo)
                .thenReturn(String.format("租户 %s 建档完成（plan= %s，rpm= %s，algo= %s）", tenantId, plan, rpm, rateAlgo));
    }

    /**
     * 查询 acme/globex 返回档案
     */
    @GetMapping("/get")
    public Mono<TenantProfileView> get(@RequestParam String tenantId) {
        return profiles.getProfile(tenantId)
                .map(TenantProfileView::from);
    }

    @GetMapping("/list")
    public Mono<List<TenantProfileView>> list() {
        return profiles.list()
                .map(list -> list.stream()
                        .map(TenantProfileView::from)
                        .toList());
    }

    @DeleteMapping("/delete")
    public Mono<String> delete(String tenantId) {
        return profiles.delete(tenantId);
    }

    /**
     * 限流决策
     */
    @GetMapping("/quota/acquire")
    public Mono<QuotaDecision> acquire(@RequestParam String tenantId) {
        return limits.tryAcquire(tenantId).map(QuotaDecision::new);
    }
}
