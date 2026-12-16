-- KEYS: stock, pending-count, pending-zset, reservation
-- ARGV: order-id, retention-seconds, desired-state
-- Returns 0 when MySQL must supply the stock again.
local state = redis.call('hget', KEYS[4], 'state')
local indexed = redis.call('zscore', KEYS[3], ARGV[1])
local stockExists = redis.call('exists', KEYS[1]) == 1
local countMatches = tonumber(redis.call('get', KEYS[2]) or '0') == redis.call('zcard', KEYS[3])

if indexed then
    local quantity = tonumber(redis.call('hget', KEYS[4], 'quantity') or '0')
    if state ~= 'RESERVED' or not countMatches or quantity <= 0 then
        -- Partially lost data must never recreate stock by incrementing a missing key.
        redis.call('del', KEYS[1])
        stockExists = false
    elseif stockExists and ARGV[3] == 'COMPENSATED' then
        redis.call('incrby', KEYS[1], quantity)
    end
    redis.call('zrem', KEYS[3], ARGV[1])
    redis.call('set', KEYS[2], redis.call('zcard', KEYS[3]))
end

if state == 'RESERVED' then
    redis.call('hset', KEYS[4], 'state', ARGV[3])
    redis.call('expire', KEYS[4], ARGV[2])
end

if stockExists and countMatches and (indexed
        or state == ARGV[3] or (not state and ARGV[3] == 'COMPENSATED')) then
    return 1
end
return 0
