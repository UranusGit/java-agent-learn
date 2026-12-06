package test.test15.platform.common.entity;

import com.mybatisflex.annotation.Column;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.KeyType;
import com.mybatisflex.annotation.Table;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 租户档案实体
 */
@Table("tenant_profile")
@Data
@NoArgsConstructor
public class TenantProfileEntity {
    @Id(keyType = KeyType.None)
    @Column("tenant_id")
    private String tenantId;
    @Column("name")
    private String name;
    @Column("plan")
    private String plan;
    @Column("rpm")
    private int rpm;
    @Column("rate_algo")
    private String rateAlgo;
    @Column("budget_line")
    private BigDecimal budgetLine;
    @Column("status")
    private String status;
    @Column(value = "create_at", onInsertValue = "now()")
    private LocalDateTime createAt;
}
