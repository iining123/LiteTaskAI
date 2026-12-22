if redis.call('EXISTS', KEYS[1]) == 0 then
  local debt = 0
  if ARGV[4] == '1' then
    local old = redis.call('HMGET', KEYS[3], 'limit', 'used', 'held')
    if old[1] then debt = math.max(0, tonumber(old[2] or 0) - tonumber(old[1])) end
  end
  redis.call('HSET', KEYS[1], 'limit', ARGV[1], 'used', debt, 'held', 0)
  redis.call('EXPIREAT', KEYS[1], ARGV[3])
end
redis.call('HSETNX', KEYS[2], 'cap', ARGV[2])
redis.call('HSETNX', KEYS[2], 'used', 0)
redis.call('HSETNX', KEYS[2], 'held', 0)
redis.call('EXPIREAT', KEYS[2], ARGV[3])
return '{}'
