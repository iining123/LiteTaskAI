local held=redis.call('HGET',KEYS[3],'held')
local journal=redis.call('HGET',KEYS[4],ARGV[1])
if not held and journal then held=cjson.decode(journal).granted end
if not held then return cjson.encode({releasedTokens=0,duplicate=true}) end
held=tonumber(held)
local q=tonumber(redis.call('HGET',KEYS[1],'held') or '-1')
local m=tonumber(redis.call('HGET',KEYS[2],'held') or '-1')
if q<held or m<held then return cjson.encode({error=50302,message='Held counters require recovery.'}) end
redis.call('HINCRBY',KEYS[1],'held',-held)
redis.call('HINCRBY',KEYS[2],'held',-held)
redis.call('DEL',KEYS[3]); redis.call('HDEL',KEYS[4],ARGV[1])
return cjson.encode({releasedTokens=held,duplicate=false})
