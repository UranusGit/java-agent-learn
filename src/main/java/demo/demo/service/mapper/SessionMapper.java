package demo.demo.service.mapper;

import com.mybatisflex.core.BaseMapper;
import demo.demo.content.entity.SessionEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface SessionMapper extends BaseMapper<SessionEntity> {
}
