local old = redis.call('GET', KEYS[3])
if old then
 local cached=cjson.decode(old)
 if cached.parameters ~= ARGV[10] then
  return cjson.encode({error=40001,message='requestId parameters do not match the original request.'})
 end
 return cjson.encode({response=cached.response, duplicate=true})
end
if tonumber(ARGV[11]) > 0 then
 local now=redis.call('TIME')
 if tonumber(now[1])*1000+tonumber(now[2])/1000 >= tonumber(ARGV[11]) then
  return cjson.encode({error=50301,message='Admission deadline exceeded.'})
 end
end
local q = redis.call('HMGET', KEYS[1], 'limit', 'used', 'held')
local m = redis.call('HMGET', KEYS[2], 'cap', 'used', 'held')
if not q[1] or not q[2] or not q[3] or not m[1] or not m[2] or not m[3] then
 return cjson.encode({error=50302,message='Quota counters require recovery.'}) end
local team = tonumber(q[1])-tonumber(q[2])-tonumber(q[3])
local personal = tonumber(ARGV[1])
if m[1] ~= '' then personal = tonumber(m[1])-tonumber(m[2])-tonumber(m[3]) end
local granted = math.min(tonumber(ARGV[1]), team, personal)
local reason = cjson.null
if granted < tonumber(ARGV[2]) then
 granted=0
 if math.min(tonumber(ARGV[1]),team) < tonumber(ARGV[2]) then reason=40201 else reason=40203 end
end
local response={decision='DENY',reservationId=cjson.null,allowedTokens=cjson.null,
 reasonCode=reason,periodKey=ARGV[8],policyVersion=ARGV[3]}
if granted > 0 then
 response.decision='ALLOW'; response.reservationId=ARGV[5]
 if granted < tonumber(ARGV[1]) then response.allowedTokens=granted end
 redis.call('HINCRBY',KEYS[1],'held',granted)
 redis.call('HINCRBY',KEYS[2],'held',granted)
 redis.call('HSET',KEYS[4],'requestId',ARGV[6],'userId',ARGV[7],'periodKey',ARGV[8],
  'held',granted,'policyVersion',ARGV[3],'extendSeq',0)
 redis.call('EXPIRE',KEYS[4],tonumber(ARGV[4])+3600)
 -- Persistent recovery journal survives reservation TTL and the Redis-to-SQL crash window.
 local journal=cjson.decode(ARGV[9]); journal.granted=granted
 redis.call('HSET',KEYS[5],ARGV[5],cjson.encode(journal))
end
if granted > 0 then
 redis.call('SET',KEYS[3],cjson.encode({response=response,parameters=ARGV[10]}),
  'EX',tonumber(ARGV[4])+3600)
end
return cjson.encode({response=response,duplicate=false,granted=granted,
 teamAvailableBefore=team,memberAvailableBefore=personal})
