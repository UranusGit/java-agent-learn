package demo.demo05.platform.common.content.entity;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.Table;
import lombok.Data;

import java.time.LocalDateTime;

@Table("robot")
@Data
public class RobotEntity {
    @Id
    private String id;
    @Column("name")
    private String name;
    @Column("prompt")
    private String prompt;
    @Column("is_enable")
    private boolean isEnable;
    @Column("model_id")
    private String modelId;
    @Column(value = "create_time", onInsertValue = "now()")
    private LocalDateTime createTime;
    @Column(value = "update_time", onUpdateValue = "now()", onInsertValue = "now()")
    private LocalDateTime updateTime;
}
