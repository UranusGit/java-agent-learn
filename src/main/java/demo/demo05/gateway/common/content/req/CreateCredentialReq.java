package demo.demo05.gateway.common.content.req;

public record CreateCredentialReq(String robotId,String sessionId,int expireTime) {
}
