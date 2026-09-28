package demo.demo04.content.converter;

import demo.demo04.content.dto.HistoryResp;
import demo.demo04.content.entity.HistoryEntity;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

@Mapper
public interface HistoryConv {
    @Mapping(source = "id", target = "id")
    @Mapping(source = "content", target = "content")
    @Mapping(source = "role", target = "role")
    @Mapping(source = "createTime", target = "createTime")
    HistoryResp entity2Resp(HistoryEntity entity);
}
