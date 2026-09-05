package demo.demo05.platform.chat.event;

/**
 * sealed 是 Java 17 引入的一个关键字，用于密封类（Sealed Classes）。
 * 它的核心作用是限制一个类或接口可以被哪些其他类或接口继承或实现
 * <p>
 * 样例：
 * // 定义一个密封接口，只允许 CreditCard 和 PayPal 实现它
 * public sealed interface PaymentMethod permits CreditCard, PayPal {
 * void pay();
 * }
 */
public sealed interface AgentEvent {
    record TokenDelta(String delta) implements AgentEvent {
    }

    record Done() implements AgentEvent {
    }
}
