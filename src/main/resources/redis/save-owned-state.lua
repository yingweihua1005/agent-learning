-- 应用主动重建和裁剪 AgentScope V0 状态时，同时校验执行租约和快照版本。
-- 即便旧执行读到了接管者的最新版本，也不能覆盖接管者的数据。
if redis.call('GET', KEYS[1]) ~= ARGV[1] then return -1 end
local current = redis.call('GET', KEYS[3]) or '0'
if current ~= ARGV[2] then return -1 end
local nextVersion = redis.call('INCR', KEYS[3])
redis.call('SET', KEYS[2], ARGV[3], 'EX', ARGV[5])
redis.call('EXPIRE', KEYS[3], ARGV[5])
redis.call('SADD', KEYS[4], ARGV[4])
redis.call('EXPIRE', KEYS[4], ARGV[5])
return nextVersion
