-- Compensate only the reservation created by this invocation, never a cached retry.
local held=redis.call('HGET',KEYS[3],'held')
local raw=redis.call('HGET',KEYS[4],ARGV[1])
if not held and raw then held=cjson.decode(raw).granted end
if held then
 held=tonumber(held)
 local q=tonumber(redis.call('HGET',KEYS[1],'held') or '-1')
 local m=tonumber(redis.call('HGET',KEYS[2],'held') or '-1')
 if q<held or m<held then return cjson.encode({error=50302}) end
 redis.call('HINCRBY',KEYS[1],'held',-held); redis.call('HINCRBY',KEYS[2],'held',-held)
 redis.call('DEL',KEYS[3]); redis.call('HDEL',KEYS[4],ARGV[1])
end
local cached=redis.call('GET',KEYS[5])
if cached and cjson.decode(cached).response.reservationId == ARGV[1] then redis.call('DEL',KEYS[5]) end
return '{}'
