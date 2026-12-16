-- KEYS: stock, pending-count, pending-zset, reservation
-- ARGV: order-id
if redis.call('exists', KEYS[1]) == 1
        and redis.call('hget', KEYS[4], 'state') == 'RESERVED'
        and redis.call('zscore', KEYS[3], ARGV[1])
        and tonumber(redis.call('get', KEYS[2]) or '0') == redis.call('zcard', KEYS[3]) then
    return 1
end
return 0
