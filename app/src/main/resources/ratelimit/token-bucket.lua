-- Token bucket for one tenant. Redis runs the whole script before any other command, so the
-- read-refill-take-write below is atomic even with many API pods hitting the same bucket.
--
-- KEYS[1]  the tenant's bucket, e.g. ratelimit:tenant:7
-- ARGV[1]  refill rate in tokens per second (the tenant's rate_limit_rps)
-- ARGV[2]  bucket size, i.e. the largest burst allowed (the tenant's rate_limit_burst)
-- Returns  { allowed (1 or 0), milliseconds until a token is available, whole tokens left }

local rate = tonumber(ARGV[1])
local burst = tonumber(ARGV[2])

-- Redis's own clock, so every pod agrees on "now" whatever their own clocks say.
local time = redis.call('TIME')
local now = tonumber(time[1]) * 1000 + math.floor(tonumber(time[2]) / 1000)

local bucket = redis.call('HMGET', KEYS[1], 'tokens', 'updated')
local tokens = tonumber(bucket[1])
local updated = tonumber(bucket[2])
if tokens == nil or updated == nil then
  tokens = burst            -- a tenant we have not seen lately starts with a full bucket
  updated = now
end

-- Refill for the time since the last request, never above the bucket size.
tokens = math.min(burst, tokens + math.max(0, now - updated) * rate / 1000)

local allowed = 0
local retry_after_ms = 0
if tokens >= 1 then
  tokens = tokens - 1
  allowed = 1
else
  retry_after_ms = math.ceil((1 - tokens) * 1000 / rate)
end

redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'updated', tostring(now))
-- A full bucket needs no state: let idle tenants' keys expire.
redis.call('PEXPIRE', KEYS[1], math.ceil(burst * 1000 / rate) + 1000)

return { allowed, retry_after_ms, math.floor(tokens) }
