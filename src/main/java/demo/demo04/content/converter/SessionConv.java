package demo.demo04.content.converter;

import demo.demo04.content.dto.SessionResp;
import demo.demo04.content.entity.SessionEntity;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

@Mapper
public interface SessionConv {
    @Mapping(source = "id", target = "id")
    @Mapping(source = "title", target = "title")
    @Mapping(source = "status", target = "status")
    @Mapping(source = "runId", target = "runId")
    @Mapping(source = "createTime", target = "createTime")
    SessionResp entity2Resp(SessionEntity entity);
}
