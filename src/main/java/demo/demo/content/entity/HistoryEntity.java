package demo.demo.content.entity;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.Table;
import lombok.Data;

import java.time.LocalDateTime;

@Table("history")
@Data
public class HistoryEntity {
    @Id
    private String id;
    @Column("session_id")
    private String sessionId;
    @Column("run_id")
    private String runId;
    @Column("content")
    private String content;
    @Column("type")
    private String type;
    @Column(value = "create_time", onInsertValue = "now()")
    private LocalDateTime createTime;
}
