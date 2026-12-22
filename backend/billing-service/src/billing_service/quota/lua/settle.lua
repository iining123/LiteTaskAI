local old=redis.call('GET',KEYS[4])
if old then
 local cached=cjson.decode(old)
 if cached.parameters ~= ARGV[6] then
  return cjson.encode({error=40001,message='Settlement parameters do not match the original request.'})
 end
 return cjson.encode({duplicate=true,billableTokens=cached.billableTokens,
 releasedTokens=cached.releasedTokens,carriedTokens=cached.carriedTokens,carryPeriodKey=cached.carryPeriodKey})
end
local held=redis.call('HGET',KEYS[3],'held')
local journal=redis.call('HGET',KEYS[5],ARGV[5])
if held then
 local r=redis.call('HMGET',KEYS[3],'requestId','userId','periodKey')
 if r[1]~=ARGV[2] or r[2]~=ARGV[3] or r[3]~=ARGV[4] then
  return cjson.encode({error=40001,message='Reservation identity mismatch.'}) end
elseif journal then
 local j=cjson.decode(journal)
 if j.request_id~=ARGV[2] or j.user_id~=ARGV[3] or j.period_key~=ARGV[4] then
  return cjson.encode({error=40001,message='Reservation identity mismatch.'}) end
 held=j.granted
end
held=tonumber(held or 0)
local q=redis.call('HMGET',KEYS[1],'used','held','limit')
local m=redis.call('HMGET',KEYS[2],'used','held')
if not q[1] or not q[2] or not q[3] or not m[1] or not m[2] or tonumber(q[2])<held or tonumber(m[2])<held then
 return cjson.encode({error=50302,message='Quota counters require recovery.'}) end
local amount=tonumber(ARGV[1])
local carried=0
local carryPeriod=cjson.null
if ARGV[8]=='1' and ARGV[7]~='' and ARGV[7]~=ARGV[4] and redis.call('EXISTS',KEYS[6])==1 then
 local current=redis.call('HMGET',KEYS[6],'limit','used','held')
 if not current[1] or not current[2] or not current[3] then return cjson.encode({error=50302}) end
 carried=math.max(0,tonumber(q[1])+amount-tonumber(q[3]))-math.max(0,tonumber(q[1])-tonumber(q[3]))
 if carried>0 then carryPeriod=ARGV[7] end
end
redis.call('HINCRBY',KEYS[1],'held',-held); redis.call('HINCRBY',KEYS[2],'held',-held)
redis.call('HINCRBY',KEYS[1],'used',amount); redis.call('HINCRBY',KEYS[2],'used',amount)
if carried>0 then redis.call('HINCRBY',KEYS[6],'used',carried) end
redis.call('DEL',KEYS[3]); redis.call('HDEL',KEYS[5],ARGV[5])
local result={duplicate=false,billableTokens=amount,releasedTokens=held,
 carriedTokens=carried,carryPeriodKey=carryPeriod}
redis.call('SET',KEYS[4],cjson.encode({parameters=ARGV[6],billableTokens=amount,releasedTokens=held,
 carriedTokens=carried,carryPeriodKey=carryPeriod}),'EX',3456000)
return cjson.encode(result)
