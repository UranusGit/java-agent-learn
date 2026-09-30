package demo.demo04.content.entity;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.Table;
import lombok.Data;

import java.time.LocalDateTime;

@Table("quota")
@Data
public class UsageEntity {
    @Id
    private String id;
    @Column("session_id")
    private String sessionId;
    @Column("run_id")
    private String runId;
    @Column("prompt_tokens")
    private Integer promptTokens;
    @Column("completion_tokens")
    private Integer completionTokens;
    @Column(value = "create_time", onInsertValue = "new()")
    private LocalDateTime createTime;
}
