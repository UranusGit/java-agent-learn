package test.test15.platform.service;

import com.mybatisflex.core.query.QueryWrapper;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import test.test15.platform.common.content.TenantProfileStatus;
import test.test15.platform.common.entity.TenantProfileEntity;
import test.test15.platform.mapper.TenantProfileMapper;

import java.math.BigDecimal;
import java.util.List;

@Service
public class TenantProfileService {
    private final TenantProfileMapper profiles;

    public TenantProfileService(TenantProfileMapper profiles) {
        this.profiles = profiles;
    }

    public Mono<Boolean> initProfile(String tenantId, String plan, int rpm, String rateAlgo) {
        return Mono.fromCallable(() -> {
            TenantProfileEntity profile = new TenantProfileEntity();
            profile.setTenantId(tenantId);
            profile.setName(tenantId);
            profile.setPlan(plan);
            profile.setRpm(rpm);
            profile.setRateAlgo(rateAlgo);
            profile.setBudgetLine(new BigDecimal("100"));
            profile.setStatus(TenantProfileStatus.ACTIVATE.name());
            int rows = profiles.update(profile, true);
            if (rows == 0) {
                profiles.insert(profile, true);
            }
            return true;
        }).subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<TenantProfileEntity> getProfile(String tenantId) {
        return Mono.fromCallable(() -> profiles.selectOneById(tenantId))
                .subscribeOn(Schedulers.boundedElastic());
    }


    public Mono<List<TenantProfileEntity>> list() {
        return Mono.fromCallable(() -> profiles.selectListByQuery(
                        QueryWrapper.create()
                                .orderBy(TenantProfileEntity::getCreateAt)
                                .desc())
                )
                .subscribeOn(Schedulers.boundedElastic());
    }

    public Mono<String> delete(String tenantId) {
        return Mono.fromCallable(() -> profiles.deleteById(tenantId))
                .thenReturn(tenantId)
                .subscribeOn(Schedulers.boundedElastic());
    }
}
