package demo.demo.service.mapper;

import com.mybatisflex.core.BaseMapper;
import demo.demo.content.entity.HistoryEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface HistoryMapper extends BaseMapper<HistoryEntity> {
}
