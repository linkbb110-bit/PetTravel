-- KEYS: stock, pending-count, reconcile-lock, optional session pending-zset
-- ARGV: lock-token, database-stock
if redis.call('get', KEYS[3]) ~= ARGV[1] then
    return -1
end
if KEYS[4] then
    if redis.call('zcard', KEYS[4]) ~= 0 then
        return -2
    end
    -- A session reservation is valid only while indexed. Clear any orphan count.
    redis.call('del', KEYS[2])
elseif tonumber(redis.call('get', KEYS[2]) or '0') ~= 0 then
    return -2
end
redis.call('set', KEYS[1], ARGV[2])
return tonumber(ARGV[2])
