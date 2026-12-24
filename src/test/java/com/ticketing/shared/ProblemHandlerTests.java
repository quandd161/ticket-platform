package com.ticketing.shared;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisLoadingException;

class ProblemHandlerTests {

    @RestController
    static class Failing {

        @GetMapping("/loading")
        void loading() {
            throw new RedisSystemException("Error in execution", new RedisLoadingException("LOADING Redis is loading the dataset in memory"));
        }

        @GetMapping("/full")
        void full() {
            throw new RedisSystemException("Error in execution", new RedisCommandExecutionException("OOM command not allowed when used memory > 'maxmemory'."));
        }

        @GetMapping("/script-bug")
        void scriptBug() {
            throw new RedisSystemException("Error in execution", new RedisCommandExecutionException("ERR user_script:1: attempt to index nil"));
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Failing()).setControllerAdvice(new ProblemHandler()).build();

    @Test
    void redisLoadingItsDatasetIsOverloaded() throws Exception {
        mvc.perform(get("/loading")).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.title").value("overloaded"));
    }

    @Test
    void fullRedisIsOverloaded() throws Exception {
        mvc.perform(get("/full")).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.title").value("overloaded"));
    }

    @Test
    void otherRedisErrorsAreNotHidden() {
        assertThatThrownBy(() -> mvc.perform(get("/script-bug"))).hasRootCauseInstanceOf(RedisCommandExecutionException.class);
    }
}
