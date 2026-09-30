package demo.demo04.mapper;

import com.mybatisflex.core.BaseMapper;
import demo.demo04.content.entity.UsageEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface UsageMapper extends BaseMapper<UsageEntity> {
}
