package demo.demo05.platform.service;

import com.mybatisflex.core.query.QueryWrapper;
import demo.demo04.content.utils.IdUtils;
import demo.demo05.platform.common.content.entity.RobotEntity;
import demo.demo05.platform.common.content.resp.RobotDetailResp;
import demo.demo05.platform.common.content.resp.RobotResp;
import demo.demo05.platform.common.content.resp.RobotsResp;
import demo.demo05.platform.mapper.RobotMapper;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class RobotService {
    private final RobotMapper mapper;

    public RobotService(RobotMapper mapper) {
        this.mapper = mapper;
    }

    public String createRobe(String name, String prompt, String modelId) {
        String robotId = IdUtils.createId();
        RobotEntity robot = new RobotEntity();
        robot.setId(robotId);
        robot.setModelId(modelId);
        robot.setName(name);
        robot.setPrompt(prompt);
        robot.setEnable(false);

        mapper.insert(robot);
        return robotId;
    }

    public RobotsResp robots(int page, int count) {
        QueryWrapper wrapper = QueryWrapper.create()
                .limit((page - 1) * count, count)
                .groupBy(RobotEntity::getId)
                .groupBy(RobotEntity::getCreateTime)
                .orderBy(RobotEntity::getCreateTime).desc();
        List<RobotResp> robots = mapper.selectListByQuery(wrapper)
                .stream().map(robot -> new RobotResp(robot.getId(), robot.getName(), robot.getCreateTime()))
                .toList();

        int total = Math.toIntExact(mapper.selectCountByQuery(wrapper));
        return new RobotsResp(robots, page, count, total);
    }

    public RobotDetailResp robot(String robotId) {
        RobotEntity robot = mapper.selectOneById(robotId);
        return new RobotDetailResp(robot.getId(), robot.getName(), robot.getPrompt(), robot.getCreateTime());
    }

    public String update(String robotId, String name, String modelId, String prompt, Boolean isEnable) {
        RobotEntity robot = new RobotEntity();
        robot.setId(robotId);
        robot.setName(name);
        robot.setModelId(modelId);
        robot.setPrompt(prompt);
        robot.setEnable(isEnable);

        mapper.update(robot);

        return robotId;
    }

    public String delete(String robotId) {
        mapper.deleteById(robotId);
        return robotId;
    }
}
