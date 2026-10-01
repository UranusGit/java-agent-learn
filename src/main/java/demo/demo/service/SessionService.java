package demo.demo.service;

import demo.demo.content.entity.SessionEntity;
import demo.demo.content.resp.SessionResp;
import demo.demo.content.resp.SessionStatusResp;
import demo.demo.service.mapper.SessionMapper;
import demo.demo.utils.IdUtils;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class SessionService {
    private final SessionMapper mapper;

    public SessionService(SessionMapper mapper) {
        this.mapper = mapper;
    }

    /**
     * 创建历史对话
     */
    public String createSession(String runId, String title, String status) {
        String sessionId = IdUtils.createId();
        SessionEntity sessionEntity = new SessionEntity();
        sessionEntity.setId(sessionId);
        sessionEntity.setRunId(runId);
        sessionEntity.setTitle(title);
        sessionEntity.setStatus(status);
        mapper.insert(sessionEntity);
        return sessionId;
    }

    public List<SessionResp> sessions() {
        return mapper.selectAll()
                .stream().map(session -> new SessionResp(session.getId(), session.getTitle()))
                .toList();

    }

    public String update(String sessionId, String runId, String status) {
        SessionEntity sessionEntity = new SessionEntity();
        sessionEntity.setId(sessionId);
        sessionEntity.setRunId(runId);
        sessionEntity.setStatus(status);
        mapper.update(sessionEntity);
        return runId;
    }

    public SessionStatusResp status(String sessionId) {
        SessionEntity sessionEntity = mapper.selectOneById(sessionId);
        return new SessionStatusResp(sessionId, sessionEntity.getStatus(), sessionEntity.getRunId());
    }
}
