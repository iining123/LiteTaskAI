package com.litetask.common.core.exception;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public class BizExceptionTest {

    @Test
    public void testBizException() {
        BizException ex = new BizException(CommonErrorCode.BAD_REQUEST);
        assertEquals(CommonErrorCode.BAD_REQUEST, ex.getErrorCode());
        assertEquals("Bad Request", ex.getMessage());

        BizException exCustom = new BizException(CommonErrorCode.BAD_REQUEST, "Custom validation error");
        assertEquals(CommonErrorCode.BAD_REQUEST, exCustom.getErrorCode());
        assertEquals("Custom validation error", exCustom.getMessage());
    }
}
