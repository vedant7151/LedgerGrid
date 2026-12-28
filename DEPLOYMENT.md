# Deploying LedgerGrid to Production

Recommended topology:
- **PostgreSQL + Auth:** Supabase (`ledgergrid` project, private schemas `accounts`, `transactions`, `ledger`, RLS enabled)
- **Redis Cache:** Upstash Redis (serverless TLS)
- **Kafka:** Redpanda Cloud Serverless or Confluent Cloud (`SASL_SSL`)
- **Backend (3 Spring Boot services):** Render, Railway, or Fly.io (Docker runtime)
- **Frontend (React + Vite):** Vercel

---

## 1. Supabase Setup (Database + Auth)

1. Confirm private schemas `accounts`, `transactions`, and `ledger` exist with RLS enabled on all tables and **not** added to the Supabase Data API exposed schemas.
2. Always use the **Session pooler** host (`aws-0-<region>.pooler.supabase.com:5432`, user `postgres.<project-ref>`, `sslmode=require`) for IPv4 PaaS containers—the direct `db.<ref>.supabase.co` host is IPv6-only.
3. In **Supabase Dashboard → Authentication → URL Configuration**:
   - Set **Site URL** to `https://<your-vercel-app>.vercel.app`.
   - Add redirect URLs for your Vercel domain (and `http://localhost:5173` if testing locally).
4. **Granting `ADMIN` role:** Backend services read authorization roles **strictly** from `app_metadata.role` (never user-editable `user_metadata`). Promote a user in the Supabase SQL Editor:
   ```sql
   UPDATE auth.users
   SET raw_app_meta_data = coalesce(raw_app_meta_data, '{}'::jsonb) || '{"role":"ADMIN"}'::jsonb
   WHERE email = 'admin@yourdomain.com';
   ```
   Have the user sign out and sign back in so the new `ES256` JWT contains `app_metadata.role = "ADMIN"`.

---

## 2. Managed Redis (Upstash) & Kafka (Redpanda / Confluent)

1. **Upstash Redis:** Create a database in the same region as your backend services. Copy host, port (`6379`), username (`default`), password, and set `REDIS_SSL_ENABLED=true`.
2. **Redpanda Cloud / Confluent Cloud:** Create a cluster and topics:
   - `transactions` (e.g., 3 partitions)
   - `transactions.DLT` (dead-letter topic)
   - Note the bootstrap server, `KAFKA_SECURITY_PROTOCOL=SASL_SSL`, mechanism (`SCRAM-SHA-256` or `PLAIN`), and JAAS config string from [`.env.prod.example`](.env.prod.example).

---

## 3. Deploy the 3 Spring Boot Services (Render / Railway / Fly.io)

Create three Docker services pointing to the repo root with these build contexts/Dockerfiles:
- `accounts-service/Dockerfile`
- `transactions-service/Dockerfile`
- `ledger-service/Dockerfile`

All three automatically bind to `${PORT}` (defaulting to `8081`, `8082`, `8083`), run as non-root `appuser`, use container-aware JVM memory limits (`MaxRAMPercentage=75.0`), emit Logstash-formatted JSON logs under `SPRING_PROFILES_ACTIVE=prod`, drain gracefully (`20s`), and expose `/actuator/health` for health checks while locking down `/actuator/prometheus` and Swagger UI to `ADMIN`/`SERVICE` roles.

Use [`.env.prod.example`](.env.prod.example) as the variable checklist for each service. Key notes:
- Set the **exact same `JWT_SECRET`** (32+ random characters) across all three services—it signs internal `SERVICE` tokens between `transactions-service` and `accounts-service`.
- Set **`CORS_ALLOWED_ORIGINS`** to your exact Vercel URL (e.g. `https://ledgergrid.vercel.app`, no trailing slash).
- `transactions-service` disables `/auth/login` and `/dev/**` automatically when `SPRING_PROFILES_ACTIVE=prod`.
- `transactions-service` needs `ACCOUNTS_URL` pointed at the deployed `accounts-service` URL (prefer private internal networking if your PaaS supports it).
- `ledger-service` optionally takes `GEMINI_API_KEY`; leave blank to use deterministic rule-based categorization and skip AI report narratives.
- **Health check path:** `/actuator/health` on all three services.

---

## 4. Deploy Frontend to Vercel

1. Import the repo in Vercel and set **Root Directory** to `frontend`.
2. Framework preset: **Vite** (Build command: `npm run build`, Output directory: `dist`). [`frontend/vercel.json`](frontend/vercel.json) already configures SPA routing and security headers.
3. Add Environment Variables from [`frontend/.env.example`](frontend/.env.example):
   - `VITE_ACCOUNTS_API_URL`
   - `VITE_TRANSACTIONS_API_URL`
   - `VITE_LEDGER_API_URL`
   - `VITE_SUPABASE_URL` (`https://<project-ref>.supabase.co`)
   - `VITE_SUPABASE_PUBLISHABLE_KEY` (use the **Publishable key** `sb_publishable_...`, **never** the Secret key `sb_secret_...`)
   - `VITE_ENABLE_DEV_TOOLS=false`
4. Deploy, then double-check that the Vercel URL matches `CORS_ALLOWED_ORIGINS` on all three backend services and the Supabase Auth **Site URL**.

---

## 5. Post-Deploy Smoke Checklist

1. `GET https://<service>/actuator/health` returns `200` (`UP`) on all three services.
2. `GET https://<service>/actuator/prometheus` returns `401` unauthenticated.
3. `POST https://<transactions-service>/auth/login` returns `401`/`404` (disabled in `prod`).
4. Sign up / sign in on Vercel via Supabase Auth, create an account, reload (persists from Supabase), run a transfer, check the ledger timeline, run **Verify Ledger Integrity**, and open **Report**.
5. Confirm `GET https://<transactions-service>/transactions/compensations/failed` returns `403` for a `USER` token and `200` for an `ADMIN` token.
