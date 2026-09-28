package demo.demo04.content.entity;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.Table;
import lombok.Data;

import java.time.LocalDateTime;

@Table("session")
@Data
public class SessionEntity {
    @Id
    private String id;
    @Column("title")
    private String title;
    @Column("status")
    private String status;
    @Column("run_id")
    private String runId;
    @Column(value = "create_time", onInsertValue = "now()")
    private LocalDateTime createTime;
    @Column(value = "update_time", onInsertValue = "now()", onUpdateValue = "now()")
    private LocalDateTime updateTime;
}
