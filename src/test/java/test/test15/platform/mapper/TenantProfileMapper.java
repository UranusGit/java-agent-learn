package test.test15.platform.mapper;

import com.mybatisflex.core.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import test.test15.platform.common.entity.TenantProfileEntity;

@Mapper
public interface TenantProfileMapper extends BaseMapper<TenantProfileEntity> {
}
