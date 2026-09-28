package demo.demo04.mapper;


import com.mybatisflex.core.BaseMapper;
import demo.demo04.content.entity.SessionEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface SessionMapper extends BaseMapper<SessionEntity> {
}
