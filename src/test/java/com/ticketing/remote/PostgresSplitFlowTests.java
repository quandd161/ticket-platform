package com.ticketing.remote;

/** Chiến lược mặc định. Ở bản tách, mọi đường trả vé do inventory tự mở transaction nên cũng tự COMMIT cùng câu trả kho. */
class PostgresSplitFlowTests extends SplitFlowTests {

    PostgresSplitFlowTests() {
        super("V2B_COMMIT_TOGETHER");
    }
}
