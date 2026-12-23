package com.ticketing.dashboard.internal;

import java.util.Map;

import org.apache.kafka.streams.state.RocksDBConfigSetter;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.Cache;
import org.rocksdb.LRUCache;
import org.rocksdb.Options;
import org.rocksdb.RocksDB;
import org.rocksdb.WriteBufferManager;

/**
 * Một trần RAM chung cho mọi bảng. Mặc định mỗi bảng ở mỗi partition có cache riêng tới 50 MB và bộ đệm ghi riêng tới 48 MB, đều nằm ngoài heap,
 * nên RAM tăng theo số bảng và số dòng. Với 400.000 dòng thì trần này bớt được khoảng 50 MB. Kafka Streams tự tạo class này cho từng bảng, nên
 * phần dùng chung phải là static.
 */
public class BoundedRocksDb implements RocksDBConfigSetter {

    private static final long TOTAL_BYTES = 96L << 20;
    private static final long WRITE_BUFFER_BYTES = 48L << 20;

    static {
        RocksDB.loadLibrary();
    }

    private static final Cache CACHE = new LRUCache(TOTAL_BYTES, -1, false, 0.1);
    private static final WriteBufferManager WRITE_BUFFERS = new WriteBufferManager(WRITE_BUFFER_BYTES, CACHE);

    @Override
    public void setConfig(String storeName, Options options, Map<String, Object> configs) {
        var table = (BlockBasedTableConfig) options.tableFormatConfig();
        table.setBlockCache(CACHE);
        table.setCacheIndexAndFilterBlocks(true); // không thì index và filter nằm ngoài trần
        table.setCacheIndexAndFilterBlocksWithHighPriority(true);
        table.setPinTopLevelIndexAndFilter(true);
        options.setTableFormatConfig(table);
        options.setWriteBufferManager(WRITE_BUFFERS);
        options.setWriteBufferSize(4 << 20);
        options.setMaxWriteBufferNumber(2);
    }

    @Override
    public void close(String storeName, Options options) {
        // CACHE và WRITE_BUFFERS dùng chung cho mọi bảng, sống tới khi tắt app
    }
}
