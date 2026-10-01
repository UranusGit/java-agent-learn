package demo.demo.service;

import com.mybatisflex.core.query.QueryWrapper;
import demo.demo.content.entity.HistoryEntity;
import demo.demo.service.mapper.HistoryMapper;
import demo.demo.utils.IdUtils;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class HistoryService {
    private final HistoryMapper history;

    public HistoryService(HistoryMapper history) {
        this.history = history;
    }

    /**
     * 添加历史记录
     */
    public String addHistory(String runId, String sessionId, String content, String type) {
        String id = IdUtils.createId();
        HistoryEntity historyEntity = new HistoryEntity();
        historyEntity.setId(id);
        historyEntity.setRunId(runId);
        historyEntity.setContent(content);
        historyEntity.setSessionId(sessionId);
        historyEntity.setType(type);

        history.insert(historyEntity);
        return runId;
    }

    public List<HistoryEntity> getHistories(String sessionId) {
        return history.selectListByQuery(QueryWrapper.create()
                .where(HistoryEntity::getSessionId).eq(sessionId)
                .orderBy(HistoryEntity::getCreateTime).asc());
    }
}
