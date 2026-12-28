const trimTrailingSlash = (value?: string) => (value ? value.trim().replace(/\/+$/, '') : '')

const ACCOUNTS_BASE = trimTrailingSlash(import.meta.env.VITE_ACCOUNTS_API_URL as string | undefined)
const TRANSACTIONS_BASE = trimTrailingSlash(import.meta.env.VITE_TRANSACTIONS_API_URL as string | undefined)
const LEDGER_BASE = trimTrailingSlash(import.meta.env.VITE_LEDGER_API_URL as string | undefined)

/**
 * Service base URLs. Empty in local dev so Vite's dev proxy handles requests;
 * set to the deployed PaaS URLs in Vercel production environment variables.
 */
export const apiUrl = {
  accounts: (path: string) => `${ACCOUNTS_BASE}${path}`,
  transactions: (path: string) => `${TRANSACTIONS_BASE}${path}`,
  ledger: (path: string) => `${LEDGER_BASE}${path}`,
}

export const showDevTools =
  import.meta.env.DEV || import.meta.env.VITE_ENABLE_DEV_TOOLS === 'true'
