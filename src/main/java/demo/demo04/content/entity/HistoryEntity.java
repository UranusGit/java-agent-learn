package demo.demo04.content.entity;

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
    @Column("content")
    private String content;
    @Column("role")
    private String role;
    @Column(value = "create_time", onInsertValue = "now()")
    private LocalDateTime createTime;
    @Column(value = "update_time", onInsertValue = "now()", onUpdateValue = "now()")
    private LocalDateTime updateTime;
}
