-- Một hold v3 trong Redis (như RedisStock.reserve), để làm đầy Redis bằng dữ liệu giống thật. ARGV[1]: số ngẫu nhiên. Dùng ở bench-redis-*.sh
local id = ARGV[1]
redis.call("INCRBY", "quota:1:" .. id, 1) redis.call("PEXPIRE", "quota:1:" .. id, 9e6)
redis.call("HSET", "hold:0197f3a2-7c1e-7000-8000-" .. id, "status", "ACTIVE", "ga", "1", "perf", "1", "qty", "1", "user", id, "key", "bench-1766561234-" .. id,
  "expires", "1766561834123", "created", "1766561234123", "phase", "1")
redis.call("PEXPIRE", "hold:0197f3a2-7c1e-7000-8000-" .. id, 4.2e6)
redis.call("SET", "idem:" .. id .. ":bench-1766561234-" .. id, "0197f3a2-7c1e-7000-8000-" .. id, "PX", 4.2e6)
return 1
