package demo.demo04.service;

import com.mybatisflex.core.query.QueryWrapper;
import demo.demo04.content.SessionStatus;
import demo.demo04.content.converter.SessionConv;
import demo.demo04.content.dto.SessionResp;
import demo.demo04.content.dto.SessionStatusResp;
import demo.demo04.content.entity.SessionEntity;
import demo.demo04.content.utils.IdUtils;
import demo.demo04.mapper.SessionMapper;
import org.mapstruct.factory.Mappers;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class SessionService {
    private final SessionMapper mapper;
    private final SessionConv conv = Mappers.getMapper(SessionConv.class);

    public SessionService(SessionMapper mapper) {
        this.mapper = mapper;
    }

    public List<SessionResp> getSessions() {
        return mapper.selectListByQuery(
                        QueryWrapper.create()
                                .orderBy(SessionEntity::getUpdateTime).desc()
                )
                .stream().map(conv::entity2Resp)
                .toList();
    }

    public String createSession(String title) {
        String sessionId = IdUtils.createId();
        String runId = IdUtils.createId();
        String status = SessionStatus.running.name();

        SessionEntity sessionEntity = new SessionEntity();
        sessionEntity.setId(sessionId);
        sessionEntity.setTitle(title);
        sessionEntity.setStatus(status);
        sessionEntity.setRunId(runId);

        mapper.insert(sessionEntity);
        return sessionId;
    }

    public SessionStatusResp getSessionStatus(String sessionId) {
        SessionEntity sessionEntity = mapper.selectOneById(sessionId);
        return new SessionStatusResp(sessionId, sessionEntity.getStatus(), sessionEntity.getRunId());
    }

    public String updateTitle(String sessionId, String title) {
        SessionEntity sessionEntity = new SessionEntity();
        sessionEntity.setId(sessionId);
        sessionEntity.setTitle(title);
        mapper.update(sessionEntity);
        return sessionId;
    }

    public void updateStatus(String sessionId, String status, String runId) {
        // TODO 增加修改缓存数据
        SessionEntity sessionEntity = new SessionEntity();
        sessionEntity.setId(sessionId);
        sessionEntity.setStatus(status);
        sessionEntity.setRunId(runId);
        mapper.update(sessionEntity);
    }
}
