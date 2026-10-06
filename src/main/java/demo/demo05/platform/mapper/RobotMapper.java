package demo.demo05.platform.mapper;

import com.mybatisflex.core.BaseMapper;
import demo.demo05.platform.common.content.entity.RobotEntity;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface RobotMapper extends BaseMapper<RobotEntity> {
}
