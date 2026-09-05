package demo.demo05;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * demo.demo05
 * ├── ApplicationDemo05.java        # 步骤 1：启动类，放包根让组件扫描覆盖全部子包
 * ├── platform/                     # 平台服务：统一对话入口 + 记忆 + 工具注册表
 * │   ├── chat/controller/          # 步骤 3：ChatController（/demo05/chat，SSE 对话入口）
 * │   ├── chat/service/             # 步骤 3：ChatService（对话业务）+ AgentEvent（事件协议）
 * │   ├── memory/service/           # 步骤 4：SessionMemory（业务线命名空间会话键）
 * │   ├── memory/config/            # 步骤 4：MemoryConfig（ChatMemory Bean 装配）
 * │   ├── tool/controller/          # 步骤 5：ToolhubController（/demo05/toolhub/register 注册端点）
 * │   └── tool/service/             # 步骤 5：ToolRegistry（注册表）+ RemoteToolCallback（远程工具回调）
 * └── business/                     # 三条业务线：互不依赖、不 import 平台任何类，只走 HTTP
 *  ├── da/                       # 数据线：controller/（步2 工具端点）+ service/（步2 工具业务）+ config/（步6 自注册）
 *  ├── cs/                       # 客服线：同构三件套（步7-8）
 *  └── km/                       # 知识线：同构三件套（步8）
 */
@SpringBootApplication
public class ApplicationDemo05 {
    public static void main(String[] args) {
        SpringApplication.run(ApplicationDemo05.class, args);
    }
}
