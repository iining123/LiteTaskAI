if redis.call('EXISTS',KEYS[3]) == 0 then return cjson.encode({error=40401}) end
local previous=redis.call('GET',KEYS[4])
if previous then
 local cached=cjson.decode(previous)
 if cached.requestedTokens ~= tonumber(ARGV[2]) then
  return cjson.encode({error=40001,message='extendSeq parameters do not match the original request.'})
 end
 return cjson.encode({response=cached.response,duplicate=true})
end
local last=tonumber(redis.call('HGET',KEYS[3],'extendSeq') or 0)
if tonumber(ARGV[1]) ~= last+1 then return cjson.encode({error=40001,message='extendSeq must be consecutive.'}) end
local q=redis.call('HMGET',KEYS[1],'limit','used','held')
local m=redis.call('HMGET',KEYS[2],'cap','used','held')
if not q[1] or not q[2] or not q[3] or not m[1] or not m[2] or not m[3] then
 return cjson.encode({error=50302}) end
local team=tonumber(q[1])-tonumber(q[2])-tonumber(q[3])
local personal=tonumber(ARGV[2])
if m[1] ~= '' then personal=tonumber(m[1])-tonumber(m[2])-tonumber(m[3]) end
local granted=math.min(tonumber(ARGV[2]),team,personal)
local response={decision='ALLOW',grantedTokens=granted,reasonCode=cjson.null}
if granted < tonumber(ARGV[3]) then
 granted=0; response={decision='DENY',grantedTokens=0,reasonCode=40203}
 if math.min(tonumber(ARGV[2]),team)<tonumber(ARGV[3]) then response.reasonCode=40201 end
else
 redis.call('HINCRBY',KEYS[1],'held',granted)
 redis.call('HINCRBY',KEYS[2],'held',granted)
 redis.call('HINCRBY',KEYS[3],'held',granted)
end
local raw=redis.call('HGET',KEYS[5],ARGV[4])
if raw then
 local journal=cjson.decode(raw); journal.granted=tonumber(redis.call('HGET',KEYS[3],'held'))
 redis.call('HSET',KEYS[5],ARGV[4],cjson.encode(journal))
end
redis.call('HSET',KEYS[3],'extendSeq',ARGV[1])
redis.call('SET',KEYS[4],cjson.encode({requestedTokens=tonumber(ARGV[2]),response=response}),'EX',math.max(1,redis.call('TTL',KEYS[3])))
return cjson.encode({response=response,duplicate=false,teamAvailableBefore=team,memberAvailableBefore=personal})
