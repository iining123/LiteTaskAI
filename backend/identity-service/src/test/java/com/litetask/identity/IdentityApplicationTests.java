package com.litetask.identity;

import com.litetask.identity.infrastructure.mapper.LoginLogMapper;
import com.litetask.identity.infrastructure.mapper.PasswordResetTokenMapper;
import com.litetask.identity.infrastructure.mapper.RefreshTokenMapper;
import com.litetask.identity.infrastructure.mapper.UsersAuthMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class IdentityApplicationTests {

    @Autowired
    private TestRestTemplate restTemplate;

    @MockBean
    private UsersAuthMapper usersAuthMapper;

    @MockBean
    private RefreshTokenMapper refreshTokenMapper;

    @MockBean
    private PasswordResetTokenMapper passwordResetTokenMapper;

    @MockBean
    private LoginLogMapper loginLogMapper;

    @MockBean
    private RedisTemplate<String, Object> redisTemplate;

    @MockBean
    private RabbitTemplate rabbitTemplate;

    @Test
    void contextLoads() {
    }

    @Test
    void openApiDocsReturnsOk() {
        ResponseEntity<String> response = restTemplate.getForEntity("/v3/api-docs", String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("\"openapi\"");
    }
}
