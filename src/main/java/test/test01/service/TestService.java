package test.test01.service;

import org.springframework.stereotype.Service;

@Service
public class TestService {
    public String test01() {
        System.out.println("Service");
        return "service 正在执行";
    }
}
