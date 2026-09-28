package demo.demo04.service;

import com.mybatisflex.core.query.QueryWrapper;
import demo.demo04.content.converter.HistoryConv;
import demo.demo04.content.dto.HistoriesResp;
import demo.demo04.content.dto.HistoryResp;
import demo.demo04.content.entity.HistoryEntity;
import demo.demo04.content.utils.IdUtils;
import demo.demo04.mapper.HistoryMapper;
import org.mapstruct.factory.Mappers;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class HistoryService {
    private static final HistoryConv conv = Mappers.getMapper(HistoryConv.class);
    private final HistoryMapper mapper;

    public HistoryService(HistoryMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 根据sessionId查询对应会话的历史记录
     */
    public HistoriesResp histories(String sessionId) {
        // TODO 增加缓存读
        List<HistoryResp> histories = mapper.selectListByQuery(
                        QueryWrapper.create()
                                .where(HistoryEntity::getSessionId).eq(sessionId)
                                .orderBy(HistoryEntity::getCreateTime).asc()
                )
                .stream().map(conv::entity2Resp)
                .toList();

        return new HistoriesResp(sessionId, histories);
    }

    /**
     * 添加最新的历史消息
     */
    public String addHistory(String sessionId, String content, String role) {
        HistoryEntity history = new HistoryEntity();
        String id = IdUtils.createId();
        history.setId(id);
        history.setSessionId(sessionId);
        history.setContent(content);
        history.setRole(role);
        mapper.insert(history);
        // TODO 增加缓存写
        return id;
    }
}
