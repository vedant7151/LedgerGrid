import React, { useState, useEffect, useRef } from 'react'
import {
  Wallet,
  ArrowRight,
  TrendingUp,
  ShieldCheck,
  ShieldAlert,
  Loader2,
  RefreshCw,
  PlusCircle,
  Copy,
  CheckCircle,
  Tag,
  User,
  Lock,
  ListRestart,
  Check,
  X,
  LogIn,
  LogOut,
  KeyRound,
  AlertTriangle,
  FileText
} from 'lucide-react'
import { apiUrl, showDevTools } from './lib/api'
import { isSupabaseAuthEnabled, supabase } from './lib/supabase'

// Interface definitions matching Spring Boot records
interface Account {
  id: string
  ownerName: string
  balance: number
  currency: string
}

interface LedgerEntry {
  id: string
  transactionId: string
  fromAccount: string
  toAccount: string
  amount: number
  currency: string
  description: string
  merchant: string
  category: string
  recordedAt: string
  chainIndex: number
  previousHash: string
  entryHash: string
  isAnomalous: boolean
  anomalyReason?: string | null
}

interface VerificationResult {
  valid: boolean
  entriesChecked: number
  message: string
  firstInvalidEntryId: string | null
  firstInvalidChainIndex: number | null
}

interface FlaggedEntryView {
  id: string
  transactionId: string
  account: string
  reason: string | null
  amount: number
  currency: string
  recordedAt: string
}

interface LedgerReport {
  period: string
  since: string
  generatedAt: string
  totalTransactions: number
  flaggedCount: number
  flaggedEntries: FlaggedEntryView[]
  categoryBreakdown: Record<string, number>
  narrative?: string
}

interface SimulatedRequestLog {
  id: number
  label: string
  timestamp: string
  status: 'PENDING' | 'SUCCESS' | 'IDEMPOTENT_BLOCK' | 'FAILED'
  details?: string
}

interface ToastNotification {
  id: string
  type: 'success' | 'error' | 'info'
  title: string
  message: string
}



export default function App() {
  // Application State
  const [accounts, setAccounts] = useState<Account[]>([])
  const [ledger, setLedger] = useState<LedgerEntry[]>([])
  const [verification, setVerification] = useState<VerificationResult | null>(null)
  
  // Loading States
  const [loadingAccounts, setLoadingAccounts] = useState(false)
  const [loadingLedger, setLoadingLedger] = useState(false)
  const [verifyingLedger, setVerifyingLedger] = useState(false)
  const [actionLoading, setActionLoading] = useState<string | null>(null)
  const [toasts, setToasts] = useState<ToastNotification[]>([])

  // Form States
  const [newAccountName, setNewAccountName] = useState('')
  const [newAccountBalance, setNewAccountBalance] = useState('1000')
  const [newAccountCurrency, setNewAccountCurrency] = useState('INR')

  const [transferFrom, setTransferFrom] = useState('')
  const [transferTo, setTransferTo] = useState('')
  const [transferAmount, setTransferAmount] = useState('')
  const [transferDesc, setTransferDesc] = useState('')
  const [transferMerchant, setTransferMerchant] = useState('')
  
  // Copy state
  const [copiedId, setCopiedId] = useState<string | null>(null)

  // --- Pure UUID Idempotency States ---
  // Each new transfer generates a fresh crypto.randomUUID(); retries reuse the same one.
  const [simLogs, setSimLogs] = useState<SimulatedRequestLog[]>([])
  const [simPanelOpen, setSimPanelOpen] = useState(false)
  const [pendingIdempotencyKey, setPendingIdempotencyKey] = useState<string | null>(null)
  const [lastTransferPayload, setLastTransferPayload] = useState<{
    from: string; to: string; amount: number; merchant: string; desc: string
  } | null>(null)
  const [simulatingError, setSimulatingError] = useState(false)
  const succeededTxnIdsRef = useRef<Set<string>>(new Set())

  // --- Auth State (Supabase Auth in prod; /auth/login demo fallback locally) ---
  const [authToken, setAuthToken] = useState<string | null>(() => sessionStorage.getItem('payflow_jwt_token'))
  const [authUser, setAuthUser] = useState<string | null>(() => sessionStorage.getItem('payflow_jwt_user'))
  const [authRole, setAuthRole] = useState<string | null>(() => sessionStorage.getItem('payflow_jwt_role'))
  const [authMode, setAuthMode] = useState<'signin' | 'signup'>('signin')
  const [loginUsername, setLoginUsername] = useState(isSupabaseAuthEnabled ? '' : 'admin')
  const [loginPassword, setLoginPassword] = useState(isSupabaseAuthEnabled ? '' : 'admin123')
  const [loginLoading, setLoginLoading] = useState(false)
  const [loginModalOpen, setLoginModalOpen] = useState(false)

  // Anomaly Report State
  const [report, setReport] = useState<LedgerReport | null>(null)
  const [reportOpen, setReportOpen] = useState(false)
  const [reportSince, setReportSince] = useState('24h')
  const [loadingReport, setLoadingReport] = useState(false)

  const applySupabaseSession = (session: { access_token: string; user: { email?: string; id: string; app_metadata?: Record<string, unknown> } } | null) => {
    if (!session) {
      sessionStorage.removeItem('payflow_jwt_token')
      sessionStorage.removeItem('payflow_jwt_user')
      sessionStorage.removeItem('payflow_jwt_role')
      setAuthToken(null)
      setAuthUser(null)
      setAuthRole(null)
      setAccounts([])
      setLedger([])
      setVerification(null)
      return null
    }
    const roleRaw = session.user.app_metadata?.role
    const role = typeof roleRaw === 'string' && roleRaw.trim() ? roleRaw.trim().toUpperCase() : 'USER'
    const userLabel = session.user.email || session.user.id
    sessionStorage.setItem('payflow_jwt_token', session.access_token)
    sessionStorage.setItem('payflow_jwt_user', userLabel)
    sessionStorage.setItem('payflow_jwt_role', role)
    setAuthToken(session.access_token)
    setAuthUser(userLabel)
    setAuthRole(role)
    return { token: session.access_token, userLabel, role }
  }

  // Restore session on mount (and subscribe to Supabase token refreshes)
  useEffect(() => {
    if (supabase) {
      supabase.auth.getSession().then(({ data }) => {
        const applied = applySupabaseSession(data.session)
        if (applied) {
          loadData(applied.token)
        }
      })
      const { data: { subscription } } = supabase.auth.onAuthStateChange((_event, session) => {
        applySupabaseSession(session)
      })
      return () => subscription.unsubscribe()
    }
    const token = sessionStorage.getItem('payflow_jwt_token')
    if (token) {
      loadData(token)
    }
  }, [])

  // Authenticated fetch wrapper (attaches Authorization: Bearer <token>)
  const authFetch = async (input: RequestInfo | URL, init: RequestInit = {}, explicitToken?: string): Promise<Response> => {
    const headers = new Headers(init.headers || {})
    const token = explicitToken || authToken || sessionStorage.getItem('payflow_jwt_token')
    if (token) {
      headers.set('Authorization', `Bearer ${token}`)
    }
    const res = await fetch(input, { ...init, headers })
    if (res.status === 401) {
      await handleLogout()
      addToast('error', 'Authentication Required', 'Unauthenticated or session expired (401). Please log in.')
    }
    return res
  }

  const handleLogin = async (e?: React.FormEvent, customUser?: string, customPass?: string) => {
    if (e) e.preventDefault()
    const userToUse = (customUser ?? loginUsername).trim()
    const passToUse = customPass ?? loginPassword
    setLoginLoading(true)
    try {
      if (supabase) {
        if (authMode === 'signup') {
          const { data, error } = await supabase.auth.signUp({ email: userToUse, password: passToUse })
          if (error) throw error
          if (data.session) {
            const applied = applySupabaseSession(data.session)
            setLoginModalOpen(false)
            addToast('success', 'Account Created', `Signed in as ${applied?.userLabel} (${applied?.role})`)
            if (applied) await loadData(applied.token)
          } else {
            addToast('info', 'Check Your Email', 'Account created. Confirm your email address, then sign in.')
            setAuthMode('signin')
          }
          return
        }
        const { data, error } = await supabase.auth.signInWithPassword({ email: userToUse, password: passToUse })
        if (error) throw error
        const applied = applySupabaseSession(data.session)
        setLoginModalOpen(false)
        addToast('success', 'Authenticated', `Signed in as ${applied?.userLabel} (${applied?.role})`)
        if (applied) await loadData(applied.token)
        return
      }

      const res = await fetch(apiUrl.transactions('/auth/login'), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ username: userToUse, password: passToUse })
      })
      if (!res.ok) {
        const err = await res.json().catch(() => ({}))
        throw new Error(err.error || 'Invalid credentials')
      }
      const data = await res.json()
      sessionStorage.setItem('payflow_jwt_token', data.token)
      sessionStorage.setItem('payflow_jwt_user', data.username)
      sessionStorage.setItem('payflow_jwt_role', data.role)
      setAuthToken(data.token)
      setAuthUser(data.username)
      setAuthRole(data.role)
      setLoginModalOpen(false)
      addToast('success', 'Authenticated', `Logged in as ${data.username} (${data.role})`)
      await loadData(data.token)
    } catch (err: any) {
      addToast('error', 'Login Failed', err.message || 'Unable to authenticate')
    } finally {
      setLoginLoading(false)
    }
  }

  const handleLogout = async () => {
    if (supabase) {
      await supabase.auth.signOut().catch(() => {})
    }
    applySupabaseSession(null)
  }



  // Toast Helper
  const addToast = (type: 'success' | 'error' | 'info', title: string, message: string) => {
    const id = Math.random().toString(36).substring(2, 9)
    setToasts(prev => [...prev, { id, type, title, message }])
    setTimeout(() => {
      removeToast(id)
    }, 6000)
  }

  const removeToast = (id: string) => {
    setToasts(prev => prev.filter(t => t.id !== id))
  }

  // Core API loader
  const loadData = async (overrideToken?: string) => {
    const token = overrideToken || authToken || sessionStorage.getItem('payflow_jwt_token')
    if (!token) return
    setLoadingLedger(true)
    setLoadingAccounts(true)
    try {
      const [ledgerRes, accountsRes] = await Promise.all([
        authFetch(apiUrl.ledger('/ledger'), {}, token),
        authFetch(apiUrl.accounts('/accounts'), {}, token)
      ])
      if (!ledgerRes.ok) throw new Error('Failed to fetch ledger logs')
      if (!accountsRes.ok) throw new Error('Failed to fetch accounts')

      const ledgerData: LedgerEntry[] = await ledgerRes.json()
      const sortedLedger = ledgerData.sort((a, b) => b.chainIndex - a.chainIndex)
      setLedger(sortedLedger)

      const fetchedAccounts: Account[] = await accountsRes.json()
      setAccounts(fetchedAccounts.sort((a, b) => a.ownerName.localeCompare(b.ownerName)))
    } catch (err: any) {
      addToast('error', 'Sync Failed', err.message || 'An unexpected error occurred while loading data.')
    } finally {
      setLoadingAccounts(false)
      setLoadingLedger(false)
    }
  }

  // Create Account Handler
  const handleCreateAccount = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!newAccountName.trim()) return
    
    setActionLoading('create_account')
    try {
      const res = await authFetch(apiUrl.accounts('/accounts'), {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          ownerName: newAccountName,
          initialBalance: parseFloat(newAccountBalance) || 0,
          currency: newAccountCurrency
        })
      })

      if (!res.ok) {
        const errorText = await res.text()
        throw new Error(errorText || 'Failed to create account')
      }

      const createdAcc: Account = await res.json()

      setAccounts(prev => [...prev, createdAcc].sort((a, b) => a.ownerName.localeCompare(b.ownerName)))
      addToast('success', 'Account Opened', `Successfully created account for ${createdAcc.ownerName}!`)
      setNewAccountName('')
      setNewAccountBalance('1000')
    } catch (err: any) {
      addToast('error', 'Creation Failed', err.message || 'Failed to open account.')
    } finally {
      setActionLoading(null)
    }
  }

  // --- Initiate a NEW transfer â€” generates a fresh random UUID as the idempotency key ---
  // The key is completely opaque: not derived from amount, accounts, description, or time.
  // If the user intentionally submits the same amounts again, a new UUID is generated
  // and it is treated as a separate, new payment.
  const handleTransfer = async (e: React.FormEvent) => {
    e.preventDefault()
    if (!transferFrom || !transferTo || !transferAmount) {
      addToast('error', 'Form Error', 'Please select both sender, receiver and specify an amount.')
      return
    }
    if (transferFrom === transferTo) {
      addToast('error', 'Form Error', 'Sender and receiver accounts must be different.')
      return
    }

    const newKey = crypto.randomUUID()
    const parsedAmount = parseFloat(transferAmount)
    const merchant = transferMerchant.trim()
    const desc = transferDesc.trim()

    // Store for retry â€” the UUID must not change between attempts of the same intent
    setPendingIdempotencyKey(newKey)
    setLastTransferPayload({ from: transferFrom, to: transferTo, amount: parsedAmount, merchant, desc })
    succeededTxnIdsRef.current = new Set()

    setSimLogs([{
      id: 1,
      label: 'Primary Transfer Request',
      timestamp: new Date().toLocaleTimeString(),
      status: 'PENDING',
      details: `Generated UUID key: ...${newKey.slice(-12)}`
    }])
    setSimPanelOpen(true)

    await sendApiRequest(newKey, 1, transferFrom, transferTo, parsedAmount, merchant, desc)
  }

  // --- Retry the last transfer reusing the EXACT same idempotency key ---
  // Backend idempotency pre-check: if the first attempt SUCCEEDED, returns the same
  // transaction row without debiting again. If it FAILED (no DB row written), processes
  // the transfer normally â€” money moves exactly once either way.
  const handleRetryLastTransfer = async () => {
    if (!pendingIdempotencyKey || !lastTransferPayload) return
    const nextId = simLogs.length + 1
    const retryNumber = nextId - 1

    setSimLogs(prev => [...prev, {
      id: nextId,
      label: `Retry Attempt #${retryNumber}`,
      timestamp: new Date().toLocaleTimeString(),
      status: 'PENDING',
      details: `Reusing UUID key: ...${pendingIdempotencyKey.slice(-12)}`
    }])

    await sendApiRequest(
      pendingIdempotencyKey,
      nextId,
      lastTransferPayload.from,
      lastTransferPayload.to,
      lastTransferPayload.amount,
      lastTransferPayload.merchant,
      lastTransferPayload.desc
    )
  }

  // --- DEV: Arm the one-shot backend error for the next /transactions call ---
  const handleSimulateError = async () => {
    setSimulatingError(true)
    try {
      const res = await authFetch(apiUrl.transactions('/dev/simulate-error'), { method: 'POST' })
      if (res.ok) {
        addToast('info', 'Error Armed', 'Next transaction call will return 503 once. Click "Execute Transfer" then retry with the same key to see safe idempotency in action.')
      } else {
        addToast('error', 'Dev Error', 'Could not arm the backend error simulation.')
      }
    } catch {
      addToast('error', 'Dev Error', 'Backend unreachable.')
    } finally {
      setSimulatingError(false)
    }
  }

  // --- Execute the actual transaction request via Vite dev proxy to Spring Boot ---
  const sendApiRequest = async (
    key: string,
    logId: number,
    from: string,
    to: string,
    amount: number,
    merchant: string,
    desc: string
  ) => {
    try {
      const res = await authFetch(apiUrl.transactions('/transactions'), {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'Idempotency-Key': key
        },
        body: JSON.stringify({
          fromAccount: from,
          toAccount: to,
          amount,
          description: desc || 'Transfer',
          merchant: merchant || 'LedgerGrid'
        })
      })

      if (!res.ok) {
        const errorData = await res.json().catch(() => ({}))
        throw new Error(errorData.message || 'Transaction rejected by core balance validation.')
      }

      const txnRes = await res.json()

      // Detect idempotent replay: backend returned the same transaction ID we already
      // recorded as succeeded in this session â€” money was NOT moved again.
      const isIdempotentReplay = succeededTxnIdsRef.current.has(txnRes.id)

      let status: 'SUCCESS' | 'IDEMPOTENT_BLOCK' = 'SUCCESS'
      let details = `Completed. Core ID: ...${txnRes.id.substring(txnRes.id.length - 8)}. Status: ${txnRes.status}`

      if (isIdempotentReplay) {
        status = 'IDEMPOTENT_BLOCK'
        details = `Idempotent replay â€” UUID key matched existing transaction. Re-served Core ID: ...${txnRes.id.substring(txnRes.id.length - 8)} without moving money again.`
        addToast('info', 'Idempotency Protected', 'Same UUID key returned existing transaction. No double-debit occurred.')
      } else {
        succeededTxnIdsRef.current.add(txnRes.id)
        addToast('success', 'Transfer Completed', `Transfer of ${amount.toFixed(2)} completed successfully.`)
        await loadData()
      }

      setSimLogs(prev => prev.map(log =>
        log.id === logId ? { ...log, status, details } : log
      ))

    } catch (err: any) {
      setSimLogs(prev => prev.map(log =>
        log.id === logId ? { ...log, status: 'FAILED', details: err.message || 'API request failed.' } : log
      ))
      addToast('error', 'Transfer Failed', err.message || 'Core validation failed. Retry with the same key â€” it is safe.')
    }
  }

  // --- Reset panel and stored transfer state for a completely new payment ---
  const handleNewTransfer = () => {
    setSimPanelOpen(false)
    setSimLogs([])
    setPendingIdempotencyKey(null)
    setLastTransferPayload(null)
    succeededTxnIdsRef.current = new Set()
    setTransferAmount('')
    setTransferDesc('')
    setTransferMerchant('')
  }

  // Copy helper
  const copyToClipboard = (text: string) => {
    navigator.clipboard.writeText(text)
    setCopiedId(text)
    setTimeout(() => setCopiedId(null), 2000)
  }

  // Get Account Owner Name helper
  const getAccountOwnerName = (id: string) => {
    const acc = accounts.find(a => a.id === id)
    return acc ? acc.ownerName : `Account (...${id.substring(id.length - 6)})`
  }

  // Ledger Verification Handler (/ledger/verify is intentionally public)
  const handleVerifyLedger = async () => {
    setVerifyingLedger(true)
    setVerification(null)
    try {
      const res = await fetch(apiUrl.ledger('/ledger/verify'))
      if (!res.ok) throw new Error('Ledger verification endpoint returned an error')
      const result: VerificationResult = await res.json()
      setVerification(result)
      if (result.valid) {
        addToast('success', 'Audit Complete', result.message || `All ${result.entriesChecked} ledger entries verified.`)
      } else {
        addToast(
          'error',
          'Audit Warning',
          `Tampering detected at chain index ${result.firstInvalidChainIndex ?? 'unknown'}.`
        )
      }
    } catch (err: any) {
      addToast('error', 'Audit Failed', err.message || 'Failed to verify ledger integrity.')
    } finally {
      setVerifyingLedger(false)
    }
  }

  // On-demand Anomaly Report Handler (JWT-protected)
  const handleLoadReport = async (since = reportSince) => {
    setReportSince(since)
    setReportOpen(true)
    setLoadingReport(true)
    try {
      const res = await authFetch(apiUrl.ledger(`/ledger/report?since=${encodeURIComponent(since)}`))
      if (!res.ok) throw new Error('Failed to load anomaly report')
      const data: LedgerReport = await res.json()
      setReport(data)
    } catch (err: any) {
      addToast('error', 'Report Failed', err.message || 'Unable to generate anomaly report.')
    } finally {
      setLoadingReport(false)
    }
  }

  return (
    <div className="min-h-screen bg-[var(--lg-canvas)] text-[var(--lg-ink)] flex flex-col">
      {/* Top Clearing Bar */}
      <header className="sticky top-0 z-40 bg-[var(--lg-surface)] border-b border-[var(--lg-border)]">
        <div className="h-[3px] bg-[var(--lg-accent)] w-full" />
        <div className="max-w-[1440px] mx-auto px-4 sm:px-6 lg:px-8 h-16 flex items-center justify-between gap-3">
          {/* Brand */}
          <div className="flex items-center gap-3 min-w-0">
            <div className="w-8 h-8 rounded-md bg-[var(--lg-accent)] text-white flex items-center justify-center shrink-0">
              <ShieldCheck className="h-4.5 w-4.5" strokeWidth={2.2} />
            </div>
            <div className="min-w-0">
              <div className="flex items-center gap-2">
                <h1 className="text-[15px] font-semibold tracking-tight text-[var(--lg-ink)] truncate">
                  LedgerGrid
                </h1>
                {showDevTools && (
                  <span className="text-[11px] font-medium bg-[var(--lg-warn-soft)] text-[var(--lg-warn)] border border-[var(--lg-warn-border)] px-1.5 py-0.5 rounded">
                    Dev
                  </span>
                )}
              </div>
              <p className="text-[12px] text-[var(--lg-ink-secondary)] hidden sm:block truncate leading-tight">
                Clearinghouse &amp; tamper-evident ledger
              </p>
            </div>
          </div>

          {/* Pipeline architecture indicator (desktop) */}
          <div className="hidden xl:flex items-center gap-2 text-[12px] text-[var(--lg-ink-secondary)]" aria-label="Service pipeline">
            <span className="px-2.5 py-1 rounded-md bg-[var(--lg-surface-muted)] border border-[var(--lg-border)] font-medium text-[var(--lg-ink)]">
              Accounts
            </span>
            <span className="w-4 h-px bg-[var(--lg-border-strong)]" />
            <span className="px-2.5 py-1 rounded-md bg-[var(--lg-surface-muted)] border border-[var(--lg-border)] font-medium text-[var(--lg-ink)]">
              Transactions &amp; outbox
            </span>
            <span className="w-4 h-px bg-[var(--lg-border-strong)]" />
            <span className="px-2.5 py-1 rounded-md bg-[var(--lg-accent-soft)] border border-[var(--lg-accent-border)] font-medium text-[var(--lg-accent)]">
              SHA-256 ledger
            </span>
          </div>

          {/* Session controls */}
          <div className="flex items-center gap-2 shrink-0">
            {authToken ? (
              <div className="flex items-center gap-2 bg-[var(--lg-surface-muted)] border border-[var(--lg-border)] pl-2.5 pr-1.5 py-1 rounded-lg max-w-[200px] sm:max-w-[280px]">
                <User className="h-3.5 w-3.5 text-[var(--lg-ink-secondary)] shrink-0" />
                <span className="text-[12px] font-medium text-[var(--lg-ink)] truncate">
                  {authUser}
                </span>
                <span className="hidden sm:inline text-[11px] font-medium text-[var(--lg-accent)] bg-[var(--lg-accent-soft)] border border-[var(--lg-accent-border)] px-1.5 py-0.5 rounded shrink-0">
                  {authRole === 'ADMIN' ? 'Admin' : 'User'}
                </span>
                <button
                  type="button"
                  onClick={handleLogout}
                  className="p-1 text-[var(--lg-ink-secondary)] hover:text-[var(--lg-danger)] hover:bg-white rounded transition-colors cursor-pointer shrink-0"
                  title="Sign out"
                  aria-label="Sign out"
                >
                  <LogOut className="h-3.5 w-3.5" />
                </button>
              </div>
            ) : (
              <button
                type="button"
                onClick={() => setLoginModalOpen(true)}
                className="inline-flex items-center gap-1.5 bg-[var(--lg-accent)] hover:bg-[var(--lg-accent-hover)] text-white text-[13px] font-medium px-3 py-1.5 rounded-lg transition-colors cursor-pointer"
              >
                <LogIn className="h-3.5 w-3.5" />
                <span>Sign in</span>
              </button>
            )}

            <button
              type="button"
              onClick={() => loadData()}
              disabled={loadingAccounts || loadingLedger || !authToken}
              className="inline-flex items-center gap-1.5 h-8 px-2.5 text-[12px] font-medium text-[var(--lg-ink)] bg-white hover:bg-[var(--lg-surface-muted)] disabled:opacity-45 border border-[var(--lg-border)] rounded-lg transition-colors cursor-pointer"
              title="Refresh accounts and ledger"
              aria-label="Refresh accounts and ledger"
            >
              <RefreshCw className={`h-3.5 w-3.5 ${(loadingAccounts || loadingLedger) ? 'animate-spin' : ''}`} />
              <span className="hidden sm:inline">Sync</span>
            </button>
          </div>
        </div>
      </header>

      {/* Authentication Modal */}
      {(!authToken || loginModalOpen) && (
        <div className="fixed inset-0 z-50 bg-[#16202A]/50 backdrop-blur-[2px] flex items-center justify-center p-4">
          <div className="bg-[var(--lg-surface)] border border-[var(--lg-border)] rounded-xl w-full max-w-md max-h-[90vh] overflow-y-auto shadow-xl">
            <div className="h-[3px] bg-[var(--lg-accent)] w-full rounded-t-xl" />
            <div className="px-6 py-5 border-b border-[var(--lg-border)] flex items-start justify-between gap-3">
              <div className="flex items-start gap-3">
                <div className="w-9 h-9 rounded-lg bg-[var(--lg-accent-soft)] border border-[var(--lg-accent-border)] text-[var(--lg-accent)] flex items-center justify-center shrink-0 mt-0.5">
                  <KeyRound className="h-4.5 w-4.5" />
                </div>
                <div>
                  <h2 className="text-[17px] font-semibold tracking-tight text-[var(--lg-ink)]">
                    Sign in to LedgerGrid
                  </h2>
                  <p className="text-[13px] text-[var(--lg-ink-secondary)] mt-0.5">
                    {isSupabaseAuthEnabled ? 'Authenticated via Supabase Auth (ES256)' : 'Local demo JWT session'}
                  </p>
                </div>
              </div>
              {authToken && (
                <button
                  type="button"
                  onClick={() => setLoginModalOpen(false)}
                  className="text-[var(--lg-ink-secondary)] hover:text-[var(--lg-ink)] p-1 rounded-md cursor-pointer"
                  aria-label="Close sign in dialog"
                >
                  <X className="h-4 w-4" />
                </button>
              )}
            </div>

            <div className="p-6">
              <p className="text-[13px] text-[var(--lg-ink-secondary)] leading-relaxed mb-5">
                Every microservice verifies your bearer token independently.
                {isSupabaseAuthEnabled
                  ? ' Sign in or create an account to inspect accounts, submit idempotent transfers, and verify the hash chain.'
                  : ' Choose a demo role or enter credentials to start.'}
              </p>

              {isSupabaseAuthEnabled ? (
                <div className="mb-5 grid grid-cols-2 gap-1 bg-[var(--lg-surface-muted)] border border-[var(--lg-border)] p-1 rounded-lg">
                  <button
                    type="button"
                    onClick={() => setAuthMode('signin')}
                    className={`py-1.5 rounded-md text-[13px] font-medium cursor-pointer transition-colors ${
                      authMode === 'signin'
                        ? 'bg-white text-[var(--lg-ink)] border border-[var(--lg-border)]'
                        : 'text-[var(--lg-ink-secondary)] hover:text-[var(--lg-ink)] border border-transparent'
                    }`}
                  >
                    Sign in
                  </button>
                  <button
                    type="button"
                    onClick={() => setAuthMode('signup')}
                    className={`py-1.5 rounded-md text-[13px] font-medium cursor-pointer transition-colors ${
                      authMode === 'signup'
                        ? 'bg-white text-[var(--lg-ink)] border border-[var(--lg-border)]'
                        : 'text-[var(--lg-ink-secondary)] hover:text-[var(--lg-ink)] border border-transparent'
                    }`}
                  >
                    Create account
                  </button>
                </div>
              ) : (
                <div className="mb-5">
                  <p className="text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-2">Quick demo users</p>
                  <div className="grid grid-cols-2 gap-2.5">
                    <button
                      type="button"
                      onClick={() => {
                        setLoginUsername('admin')
                        setLoginPassword('admin123')
                        handleLogin(undefined, 'admin', 'admin123')
                      }}
                      className="p-3 border border-[var(--lg-border)] hover:border-[var(--lg-accent)] bg-[var(--lg-canvas)] hover:bg-[var(--lg-accent-soft)] rounded-lg text-left transition-colors cursor-pointer"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-[13px] font-semibold text-[var(--lg-ink)]">admin</span>
                        <span className="text-[11px] font-medium text-[var(--lg-accent)] bg-[var(--lg-accent-soft)] border border-[var(--lg-accent-border)] px-1.5 py-0.5 rounded">
                          Admin
                        </span>
                      </div>
                      <span className="text-[12px] text-[var(--lg-ink-muted)] font-mono">admin123</span>
                    </button>

                    <button
                      type="button"
                      onClick={() => {
                        setLoginUsername('user')
                        setLoginPassword('user123')
                        handleLogin(undefined, 'user', 'user123')
                      }}
                      className="p-3 border border-[var(--lg-border)] hover:border-[var(--lg-accent)] bg-[var(--lg-canvas)] hover:bg-[var(--lg-accent-soft)] rounded-lg text-left transition-colors cursor-pointer"
                    >
                      <div className="flex items-center justify-between gap-2">
                        <span className="text-[13px] font-semibold text-[var(--lg-ink)]">user</span>
                        <span className="text-[11px] font-medium text-[var(--lg-ink-secondary)] bg-white border border-[var(--lg-border)] px-1.5 py-0.5 rounded">
                          User
                        </span>
                      </div>
                      <span className="text-[12px] text-[var(--lg-ink-muted)] font-mono">user123</span>
                    </button>
                  </div>
                </div>
              )}

              <form onSubmit={(e) => handleLogin(e)} className="space-y-4">
                <div>
                  <label htmlFor="auth-email" className="block text-[13px] font-medium text-[var(--lg-ink)] mb-1.5">
                    {isSupabaseAuthEnabled ? 'Email address' : 'Username'}
                  </label>
                  <input
                    id="auth-email"
                    type={isSupabaseAuthEnabled ? 'email' : 'text'}
                    required
                    value={loginUsername}
                    onChange={(e) => setLoginUsername(e.target.value)}
                    placeholder={isSupabaseAuthEnabled ? 'you@example.com' : 'Enter username'}
                    className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[14px] text-[var(--lg-ink)] placeholder-[#8C9AA8] focus:border-[var(--lg-accent)] transition-colors"
                  />
                </div>

                <div>
                  <label htmlFor="auth-password" className="block text-[13px] font-medium text-[var(--lg-ink)] mb-1.5">
                    Password
                  </label>
                  <input
                    id="auth-password"
                    type="password"
                    required
                    minLength={isSupabaseAuthEnabled ? 6 : undefined}
                    value={loginPassword}
                    onChange={(e) => setLoginPassword(e.target.value)}
                    placeholder={isSupabaseAuthEnabled ? 'Minimum 6 characters' : 'Enter password'}
                    className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[14px] text-[var(--lg-ink)] placeholder-[#8C9AA8] focus:border-[var(--lg-accent)] transition-colors"
                  />
                </div>

                <button
                  type="submit"
                  disabled={loginLoading}
                  className="w-full py-2.5 bg-[var(--lg-accent)] hover:bg-[var(--lg-accent-hover)] disabled:opacity-50 text-white text-[14px] font-medium rounded-lg cursor-pointer inline-flex items-center justify-center gap-2 transition-colors"
                >
                  {loginLoading ? (
                    <>
                      <Loader2 className="h-4 w-4 animate-spin" />
                      <span>Authenticating...</span>
                    </>
                  ) : (
                    <>
                      <LogIn className="h-4 w-4" />
                      <span>{isSupabaseAuthEnabled ? (authMode === 'signup' ? 'Create account' : 'Sign in') : 'Sign in'}</span>
                    </>
                  )}
                </button>
              </form>
            </div>
          </div>
        </div>
      )}

      {/* Toast Notifications */}
      <div className="fixed bottom-4 right-4 z-50 flex flex-col gap-2.5 w-[calc(100vw-2rem)] sm:w-96 pointer-events-none">
        {toasts.map((t) => (
          <div
            key={t.id}
            role="status"
            className={`p-3.5 rounded-lg border bg-white shadow-md flex items-start gap-2.5 pointer-events-auto ${
              t.type === 'success'
                ? 'border-[var(--lg-accent-border)]'
                : t.type === 'error'
                  ? 'border-[var(--lg-danger-border)]'
                  : 'border-[var(--lg-border)]'
            }`}
          >
            {t.type === 'success' && <CheckCircle className="h-4 w-4 text-[var(--lg-accent)] shrink-0 mt-0.5" />}
            {t.type === 'error' && <ShieldAlert className="h-4 w-4 text-[var(--lg-danger)] shrink-0 mt-0.5" />}
            {t.type === 'info' && <Lock className="h-4 w-4 text-[var(--lg-ink-secondary)] shrink-0 mt-0.5" />}

            <div className="flex-1 min-w-0">
              <p className="text-[13px] font-semibold text-[var(--lg-ink)] leading-snug">{t.title}</p>
              <p className="text-[12px] text-[var(--lg-ink-secondary)] mt-0.5 leading-relaxed break-words">{t.message}</p>
            </div>

            <button
              type="button"
              onClick={() => removeToast(t.id)}
              className="text-[var(--lg-ink-muted)] hover:text-[var(--lg-ink)] cursor-pointer shrink-0 p-0.5"
              aria-label="Dismiss notification"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          </div>
        ))}
      </div>

      {/* Main Responsive Workbench */}
      <main className="flex-1 max-w-[1440px] w-full mx-auto px-4 sm:px-6 lg:px-8 py-6 lg:py-8">
        <div className="grid grid-cols-1 lg:grid-cols-12 gap-6 items-start">
          {/* Left Rail: Transfer Workbench + Accounts */}
          <div className="lg:col-span-5 flex flex-col gap-6 order-2 lg:order-1">
            {/* Initiate Transfer & Inline Idempotency Log */}
            <section className="bg-[var(--lg-surface)] border border-[var(--lg-border)] rounded-xl overflow-hidden">
              <div className="px-5 py-4 border-b border-[var(--lg-border)] flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <TrendingUp className="h-4 w-4 text-[var(--lg-accent)]" />
                  <h2 className="text-[15px] font-semibold tracking-tight text-[var(--lg-ink)]">
                    Initiate transfer
                  </h2>
                </div>
                <span className="text-[12px] text-[var(--lg-ink-secondary)] inline-flex items-center gap-1">
                  <Lock className="h-3.5 w-3.5 text-[var(--lg-accent)]" />
                  Idempotent UUID
                </span>
              </div>

              <form onSubmit={handleTransfer} className="p-5 space-y-4">
                <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-1 gap-3.5">
                  <div>
                    <label htmlFor="tx-from" className="block text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-1">
                      From account (debit)
                    </label>
                    <select
                      id="tx-from"
                      required
                      value={transferFrom}
                      onChange={(e) => setTransferFrom(e.target.value)}
                      className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[13px] text-[var(--lg-ink)] focus:border-[var(--lg-accent)] cursor-pointer"
                    >
                      <option value="">Select debit account</option>
                      {accounts.map((acc) => (
                        <option key={`from-${acc.id}`} value={acc.id}>
                          {acc.ownerName} ({acc.balance.toFixed(2)} {acc.currency})
                        </option>
                      ))}
                    </select>
                  </div>

                  <div>
                    <label htmlFor="tx-to" className="block text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-1">
                      To account (credit)
                    </label>
                    <select
                      id="tx-to"
                      required
                      value={transferTo}
                      onChange={(e) => setTransferTo(e.target.value)}
                      className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[13px] text-[var(--lg-ink)] focus:border-[var(--lg-accent)] cursor-pointer"
                    >
                      <option value="">Select credit account</option>
                      {accounts.map((acc) => (
                        <option key={`to-${acc.id}`} value={acc.id}>
                          {acc.ownerName} ({acc.balance.toFixed(2)} {acc.currency})
                        </option>
                      ))}
                    </select>
                  </div>
                </div>

                <div>
                  <label htmlFor="tx-amount" className="block text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-1">
                    Amount
                  </label>
                  <input
                    id="tx-amount"
                    type="number"
                    required
                    min="0.01"
                    step="any"
                    value={transferAmount}
                    onChange={(e) => setTransferAmount(e.target.value)}
                    placeholder="0.00"
                    className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[15px] font-medium tabular-nums text-[var(--lg-ink)] placeholder-[#8C9AA8] focus:border-[var(--lg-accent)]"
                  />
                </div>

                <div className="grid grid-cols-1 sm:grid-cols-2 gap-3">
                  <div>
                    <label htmlFor="tx-merchant" className="block text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-1">
                      Merchant
                    </label>
                    <input
                      id="tx-merchant"
                      type="text"
                      value={transferMerchant}
                      onChange={(e) => setTransferMerchant(e.target.value)}
                      placeholder="e.g. Blue Tokai"
                      className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[13px] text-[var(--lg-ink)] placeholder-[#8C9AA8] focus:border-[var(--lg-accent)]"
                    />
                  </div>

                  <div>
                    <label htmlFor="tx-desc" className="block text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-1">
                      Description
                    </label>
                    <input
                      id="tx-desc"
                      type="text"
                      value={transferDesc}
                      onChange={(e) => setTransferDesc(e.target.value)}
                      placeholder="e.g. Morning coffee"
                      className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[13px] text-[var(--lg-ink)] placeholder-[#8C9AA8] focus:border-[var(--lg-accent)]"
                    />
                  </div>
                </div>

                <p className="text-[12px] text-[var(--lg-ink-secondary)] leading-relaxed bg-[var(--lg-canvas)] border border-[var(--lg-border)] rounded-lg px-3 py-2.5">
                  Each transfer generates a random UUID <code className="font-mono text-[11px] text-[var(--lg-ink)]">Idempotency-Key</code>. Retrying reuses the exact key so the ledger never double-charges.
                </p>

                <div className="flex flex-col sm:flex-row gap-2 pt-1">
                  <button
                    type="submit"
                    className="flex-1 py-2.5 px-4 bg-[var(--lg-accent)] hover:bg-[var(--lg-accent-hover)] text-white text-[13px] font-medium rounded-lg cursor-pointer inline-flex items-center justify-center gap-2 transition-colors"
                  >
                    <span>Execute transfer</span>
                  </button>
                  <button
                    type="button"
                    onClick={handleRetryLastTransfer}
                    disabled={!pendingIdempotencyKey || !lastTransferPayload}
                    className="py-2.5 px-3.5 border border-[var(--lg-border)] bg-white hover:bg-[var(--lg-surface-muted)] disabled:opacity-45 disabled:cursor-not-allowed text-[var(--lg-ink)] text-[13px] font-medium rounded-lg cursor-pointer inline-flex items-center justify-center gap-1.5 transition-colors"
                  >
                    <RefreshCw className="h-3.5 w-3.5" />
                    <span>Retry same key</span>
                  </button>
                </div>

                {showDevTools && (
                  <div className="pt-2 border-t border-[var(--lg-border)] flex flex-col sm:flex-row sm:items-center justify-between gap-2">
                    <span className="text-[12px] text-[var(--lg-ink-secondary)]">
                      Fault injection: arms a one-shot 503 for retry testing.
                    </span>
                    <button
                      type="button"
                      onClick={handleSimulateError}
                      disabled={simulatingError}
                      className="shrink-0 py-1.5 px-3 border border-[var(--lg-warn-border)] bg-[var(--lg-warn-soft)] hover:bg-[#FCEACA] disabled:opacity-50 text-[var(--lg-warn)] text-[12px] font-medium rounded-lg cursor-pointer inline-flex items-center justify-center gap-1.5 transition-colors"
                    >
                      {simulatingError ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <ShieldAlert className="h-3.5 w-3.5" />}
                      <span>Simulate 503</span>
                    </button>
                  </div>
                )}
              </form>

              {/* Inline Idempotency Request Log (replaces floating overlapping overlay) */}
              {simPanelOpen && simLogs.length > 0 && (
                <div className="border-t border-[var(--lg-border)] bg-[var(--lg-canvas)] p-5 space-y-3">
                  <div className="flex items-center justify-between gap-2">
                    <h3 className="text-[13px] font-semibold text-[var(--lg-ink)] flex items-center gap-1.5">
                      <ShieldCheck className="h-4 w-4 text-[var(--lg-accent)]" />
                      Idempotency request log
                    </h3>
                    <button
                      type="button"
                      onClick={handleNewTransfer}
                      className="text-[12px] font-medium text-[var(--lg-ink-secondary)] hover:text-[var(--lg-ink)] cursor-pointer"
                    >
                      Clear for new transfer
                    </button>
                  </div>

                  {pendingIdempotencyKey && (
                    <div className="bg-white border border-[var(--lg-border)] rounded-lg px-3 py-2 flex items-center justify-between gap-2">
                      <div className="min-w-0">
                        <p className="text-[11px] text-[var(--lg-ink-muted)]">Active idempotency key</p>
                        <code className="block font-mono text-[12px] text-[var(--lg-ink)] truncate select-all">
                          {pendingIdempotencyKey}
                        </code>
                      </div>
                      <button
                        type="button"
                        onClick={() => copyToClipboard(pendingIdempotencyKey)}
                        className="p-1.5 text-[var(--lg-ink-secondary)] hover:text-[var(--lg-accent)] rounded cursor-pointer shrink-0"
                        title="Copy idempotency key"
                        aria-label="Copy idempotency key"
                      >
                        {copiedId === pendingIdempotencyKey ? <Check className="h-3.5 w-3.5 text-[var(--lg-accent)]" /> : <Copy className="h-3.5 w-3.5" />}
                      </button>
                    </div>
                  )}

                  <div className="space-y-2 max-h-56 overflow-y-auto pr-0.5">
                    {simLogs.map((log) => (
                      <div
                        key={log.id}
                        className="bg-white border border-[var(--lg-border)] rounded-lg p-3 flex items-start justify-between gap-3"
                      >
                        <div className="min-w-0 flex-1">
                          <div className="flex items-center gap-2 flex-wrap">
                            <span className="text-[13px] font-medium text-[var(--lg-ink)]">{log.label}</span>
                            <span className="text-[11px] text-[var(--lg-ink-muted)] tabular-nums">{log.timestamp}</span>
                          </div>
                          <p className="text-[12px] text-[var(--lg-ink-secondary)] mt-0.5 leading-relaxed break-words">
                            {log.details}
                          </p>
                        </div>
                        <span
                          className={`text-[11px] font-medium px-2 py-0.5 rounded border inline-flex items-center gap-1 shrink-0 ${
                            log.status === 'PENDING'
                              ? 'bg-[var(--lg-warn-soft)] text-[var(--lg-warn)] border-[var(--lg-warn-border)]'
                              : log.status === 'SUCCESS'
                                ? 'bg-[var(--lg-accent-soft)] text-[var(--lg-accent)] border-[var(--lg-accent-border)]'
                                : log.status === 'IDEMPOTENT_BLOCK'
                                  ? 'bg-[var(--lg-surface-muted)] text-[var(--lg-ink)] border-[var(--lg-border-strong)]'
                                  : 'bg-[var(--lg-danger-soft)] text-[var(--lg-danger)] border-[var(--lg-danger-border)]'
                          }`}
                        >
                          {log.status === 'PENDING' && <Loader2 className="h-3 w-3 animate-spin" />}
                          {log.status === 'SUCCESS' && <Check className="h-3 w-3" />}
                          {log.status === 'IDEMPOTENT_BLOCK' && <Lock className="h-3 w-3" />}
                          {log.status === 'FAILED' && <X className="h-3 w-3" />}
                          {log.status === 'IDEMPOTENT_BLOCK'
                            ? 'Replayed safely'
                            : log.status === 'SUCCESS'
                              ? 'Completed'
                              : log.status === 'PENDING'
                                ? 'Pending'
                                : 'Failed'}
                        </span>
                      </div>
                    ))}
                  </div>
                </div>
              )}
            </section>

            {/* Accounts Section */}
            <section className="bg-[var(--lg-surface)] border border-[var(--lg-border)] rounded-xl overflow-hidden">
              <div className="px-5 py-4 border-b border-[var(--lg-border)] flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <Wallet className="h-4 w-4 text-[var(--lg-accent)]" />
                  <h2 className="text-[15px] font-semibold tracking-tight text-[var(--lg-ink)]">
                    Accounts
                  </h2>
                  <span className="text-[12px] font-medium tabular-nums text-[var(--lg-ink-secondary)] bg-[var(--lg-surface-muted)] border border-[var(--lg-border)] px-2 py-0.5 rounded-full">
                    {accounts.length}
                  </span>
                </div>
                {loadingAccounts && <Loader2 className="h-4 w-4 text-[var(--lg-accent)] animate-spin shrink-0" />}
              </div>

              {/* Open new account */}
              <form onSubmit={handleCreateAccount} className="p-5 bg-[var(--lg-canvas)] border-b border-[var(--lg-border)] space-y-3">
                <p className="text-[12px] font-medium text-[var(--lg-ink-secondary)] flex items-center gap-1.5">
                  <PlusCircle className="h-3.5 w-3.5 text-[var(--lg-accent)]" />
                  Open a new account
                </p>
                <input
                  type="text"
                  required
                  value={newAccountName}
                  onChange={(e) => setNewAccountName(e.target.value)}
                  placeholder="Account holder name"
                  aria-label="Account holder name"
                  className="w-full bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[13px] text-[var(--lg-ink)] placeholder-[#8C9AA8] focus:border-[var(--lg-accent)]"
                />
                <div className="grid grid-cols-1 sm:grid-cols-3 gap-2.5">
                  <input
                    type="number"
                    required
                    min="0"
                    value={newAccountBalance}
                    onChange={(e) => setNewAccountBalance(e.target.value)}
                    aria-label="Opening balance"
                    placeholder="Opening balance"
                    className="sm:col-span-1 bg-white border border-[var(--lg-border)] rounded-lg py-2 px-3 text-[13px] tabular-nums text-[var(--lg-ink)] focus:border-[var(--lg-accent)]"
                  />
                  <select
                    value={newAccountCurrency}
                    onChange={(e) => setNewAccountCurrency(e.target.value)}
                    aria-label="Currency"
                    className="sm:col-span-1 bg-white border border-[var(--lg-border)] rounded-lg py-2 px-2.5 text-[13px] text-[var(--lg-ink)] focus:border-[var(--lg-accent)] cursor-pointer"
                  >
                    <option value="INR">INR</option>
                    <option value="USD">USD</option>
                    <option value="EUR">EUR</option>
                    <option value="GBP">GBP</option>
                  </select>
                  <button
                    type="submit"
                    disabled={actionLoading === 'create_account'}
                    className="sm:col-span-1 py-2 px-3 bg-white hover:bg-[var(--lg-accent-soft)] border border-[var(--lg-border-strong)] hover:border-[var(--lg-accent)] disabled:opacity-50 text-[var(--lg-ink)] hover:text-[var(--lg-accent)] text-[13px] font-medium rounded-lg cursor-pointer transition-colors inline-flex items-center justify-center"
                  >
                    {actionLoading === 'create_account' ? <Loader2 className="h-4 w-4 animate-spin" /> : 'Open account'}
                  </button>
                </div>
              </form>

              {/* Tabular account list */}
              {accounts.length === 0 ? (
                <div className="p-8 text-center">
                  <Wallet className="h-7 w-7 text-[var(--lg-ink-muted)] mx-auto mb-2" />
                  <p className="text-[14px] font-medium text-[var(--lg-ink)]">No accounts loaded yet</p>
                  <p className="text-[13px] text-[var(--lg-ink-secondary)] mt-1">
                    {authToken ? 'Open an account above to start transferring.' : 'Sign in to load accounts from Supabase.'}
                  </p>
                </div>
              ) : (
                <ul className="divide-y divide-[var(--lg-border)] max-h-[420px] overflow-y-auto">
                  {accounts.map((acc) => (
                    <li
                      key={acc.id}
                      className="px-5 py-3.5 hover:bg-[var(--lg-canvas)] transition-colors flex flex-col gap-1.5"
                    >
                      <div className="flex items-baseline justify-between gap-3">
                        <span className="text-[14px] font-semibold text-[var(--lg-ink)] truncate">
                          {acc.ownerName}
                        </span>
                        <span className="text-[14px] font-semibold tabular-nums text-[var(--lg-ink)] shrink-0">
                          {acc.balance.toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })}{' '}
                          <span className="text-[12px] font-medium text-[var(--lg-ink-secondary)]">{acc.currency}</span>
                        </span>
                      </div>
                      <div className="flex items-center justify-between gap-2">
                        <div className="flex items-center gap-1.5 min-w-0">
                          <code className="font-mono text-[11px] text-[var(--lg-ink-muted)] truncate" title={acc.id}>
                            {acc.id}
                          </code>
                          <button
                            type="button"
                            onClick={() => copyToClipboard(acc.id)}
                            className="text-[var(--lg-ink-muted)] hover:text-[var(--lg-accent)] cursor-pointer shrink-0 p-0.5"
                            title="Copy account ID"
                            aria-label={`Copy account ID for ${acc.ownerName}`}
                          >
                            {copiedId === acc.id ? (
                              <Check className="h-3 w-3 text-[var(--lg-accent)]" />
                            ) : (
                              <Copy className="h-3 w-3" />
                            )}
                          </button>
                        </div>
                        <button
                          type="button"
                          onClick={() => setTransferFrom(acc.id)}
                          className="text-[12px] font-medium text-[var(--lg-accent)] hover:underline cursor-pointer shrink-0"
                        >
                          Use as sender
                        </button>
                      </div>
                    </li>
                  ))}
                </ul>
              )}
            </section>
          </div>

          {/* Right Primary Column: Chain Integrity + Hash-Chained Ledger */}
          <div className="lg:col-span-7 flex flex-col gap-6 order-1 lg:order-2">
            {/* Integrity & Audit Control Strip */}
            <section className="bg-[var(--lg-surface)] border border-[var(--lg-border)] rounded-xl p-5 space-y-4">
              <div className="flex flex-col sm:flex-row sm:items-center justify-between gap-4">
                <div>
                  <h2 className="text-[16px] font-semibold tracking-tight text-[var(--lg-ink)] flex items-center gap-2">
                    <ShieldCheck className="h-4.5 w-4.5 text-[var(--lg-accent)]" />
                    Cryptographic chain audit
                  </h2>
                  <p className="text-[13px] text-[var(--lg-ink-secondary)] mt-1 max-w-[58ch]">
                    Re-hashes every stored entryâ€”including anomaly metadataâ€”to detect edits, deletions, or reordering.
                  </p>
                </div>

                <div className="flex items-center gap-2 shrink-0 flex-wrap">
                  <button
                    type="button"
                    onClick={handleVerifyLedger}
                    disabled={verifyingLedger}
                    className="py-2 px-3.5 bg-[var(--lg-accent)] hover:bg-[var(--lg-accent-hover)] disabled:opacity-50 text-white text-[13px] font-medium rounded-lg cursor-pointer inline-flex items-center gap-1.5 transition-colors"
                  >
                    {verifyingLedger ? (
                      <>
                        <Loader2 className="h-3.5 w-3.5 animate-spin" />
                        <span>Verifying...</span>
                      </>
                    ) : (
                      <>
                        <ShieldCheck className="h-3.5 w-3.5" />
                        <span>Verify integrity</span>
                      </>
                    )}
                  </button>

                  <button
                    type="button"
                    onClick={() => handleLoadReport(reportSince)}
                    disabled={!authToken}
                    className="py-2 px-3.5 bg-white hover:bg-[var(--lg-surface-muted)] disabled:opacity-45 border border-[var(--lg-border)] text-[var(--lg-ink)] text-[13px] font-medium rounded-lg cursor-pointer inline-flex items-center gap-1.5 transition-colors"
                  >
                    <FileText className="h-3.5 w-3.5 text-[var(--lg-ink-secondary)]" />
                    <span>Risk report</span>
                  </button>
                </div>
              </div>

              {verification && (
                <div
                  role="status"
                  className={`p-4 rounded-lg border flex items-start gap-3 ${
                    verification.valid
                      ? 'bg-[var(--lg-accent-soft)] border-[var(--lg-accent-border)] text-[#0A3D34]'
                      : 'bg-[var(--lg-danger-soft)] border-[var(--lg-danger-border)] text-[#7A1811]'
                  }`}
                >
                  {verification.valid ? (
                    <ShieldCheck className="h-5 w-5 text-[var(--lg-accent)] shrink-0 mt-0.5" />
                  ) : (
                    <ShieldAlert className="h-5 w-5 text-[var(--lg-danger)] shrink-0 mt-0.5" />
                  )}
                  <div className="min-w-0">
                    <p className="text-[14px] font-semibold">
                      {verification.valid
                        ? `Chain intact â€” ${verification.entriesChecked} entries verified`
                        : `Tampering detected at block #${verification.firstInvalidChainIndex ?? 'unknown'}`}
                    </p>
                    <p className="text-[13px] mt-0.5 leading-relaxed opacity-90 break-words">
                      {verification.message}
                    </p>
                    {!verification.valid && verification.firstInvalidEntryId && (
                      <p className="font-mono text-[12px] mt-1.5 break-all">
                        First invalid entry ID: {verification.firstInvalidEntryId}
                      </p>
                    )}
                  </div>
                </div>
              )}
            </section>

            {/* Hash-Chained Ledger Feed (primary visual centerpiece) */}
            <section className="bg-[var(--lg-surface)] border border-[var(--lg-border)] rounded-xl overflow-hidden">
              <div className="px-5 py-4 border-b border-[var(--lg-border)] flex items-center justify-between gap-2">
                <div className="flex items-center gap-2">
                  <ListRestart className="h-4 w-4 text-[var(--lg-accent)]" />
                  <h2 className="text-[15px] font-semibold tracking-tight text-[var(--lg-ink)]">
                    Hash-chained ledger
                  </h2>
                  <span className="text-[12px] font-medium tabular-nums text-[var(--lg-ink-secondary)] bg-[var(--lg-surface-muted)] border border-[var(--lg-border)] px-2 py-0.5 rounded-full">
                    {ledger.length}
                  </span>
                </div>
                {loadingLedger && <Loader2 className="h-4 w-4 text-[var(--lg-accent)] animate-spin shrink-0" />}
              </div>

              {ledger.length === 0 ? (
                <div className="p-10 text-center">
                  <ListRestart className="h-8 w-8 text-[var(--lg-ink-muted)] mx-auto mb-2.5" />
                  <p className="text-[15px] font-medium text-[var(--lg-ink)]">No blocks recorded yet</p>
                  <p className="text-[13px] text-[var(--lg-ink-secondary)] mt-1 max-w-[42ch] mx-auto">
                    {authToken
                      ? 'Execute a transfer to append block #0 and link its SHA-256 hash into the chain.'
                      : 'Sign in to inspect the append-only ledger chain.'}
                  </p>
                </div>
              ) : (
                <div className="p-5">
                  <ol className="relative space-y-4">
                    {/* Continuous chain spine */}
                    <div
                      aria-hidden="true"
                      className="hidden sm:block absolute left-[17px] top-4 bottom-4 w-[2px] bg-[var(--lg-accent-border)]"
                    />

                    {ledger.map((entry) => (
                      <li key={entry.id} className="relative flex gap-3 sm:gap-4 items-stretch">
                        {/* Sequence block marker */}
                        <div className="hidden sm:flex flex-col items-center shrink-0 z-10">
                          <span className="w-9 h-9 rounded-lg bg-[var(--lg-surface)] border-2 border-[var(--lg-accent)] text-[var(--lg-accent)] font-mono text-[12px] font-semibold flex items-center justify-center tabular-nums">
                            #{entry.chainIndex}
                          </span>
                        </div>

                        {/* Ledger entry block */}
                        <article className="flex-1 min-w-0 bg-[var(--lg-canvas)] hover:bg-white border border-[var(--lg-border)] hover:border-[var(--lg-border-strong)] rounded-lg p-4 transition-colors">
                          <div className="flex flex-col sm:flex-row sm:items-baseline justify-between gap-1.5">
                            <div className="min-w-0 flex items-center gap-2 flex-wrap">
                              <span className="sm:hidden font-mono text-[11px] font-semibold text-[var(--lg-accent)] bg-[var(--lg-accent-soft)] border border-[var(--lg-accent-border)] px-1.5 py-0.5 rounded">
                                #{entry.chainIndex}
                              </span>
                              <p className="text-[14px] font-semibold text-[var(--lg-ink)] break-words">
                                {getAccountOwnerName(entry.fromAccount)}{' '}
                                <ArrowRight className="inline h-3.5 w-3.5 text-[var(--lg-ink-muted)] mx-0.5" aria-label="to" />{' '}
                                {getAccountOwnerName(entry.toAccount)}
                              </p>
                            </div>
                            <p className="text-[15px] font-semibold tabular-nums text-[var(--lg-ink)] shrink-0">
                              {entry.amount.toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 })}{' '}
                              <span className="text-[12px] font-medium text-[var(--lg-ink-secondary)]">{entry.currency}</span>
                            </p>
                          </div>

                          <div className="mt-1.5 flex items-center gap-x-3 gap-y-1 flex-wrap text-[12px] text-[var(--lg-ink-secondary)]">
                            <span className="tabular-nums">
                              {new Date(entry.recordedAt).toLocaleString(undefined, {
                                month: 'short',
                                day: 'numeric',
                                hour: '2-digit',
                                minute: '2-digit',
                              })}
                            </span>
                            {entry.merchant && (
                              <span className="font-medium text-[var(--lg-ink)]">{entry.merchant}</span>
                            )}
                            {entry.description && (
                              <span className="italic text-[var(--lg-ink-secondary)]">&ldquo;{entry.description}&rdquo;</span>
                            )}
                            <code className="font-mono text-[11px] text-[var(--lg-ink-muted)]" title={entry.transactionId}>
                              tx {entry.transactionId.slice(-8)}
                            </code>
                          </div>

                          {/* Cryptographic link + classification footer */}
                          <div className="mt-3 pt-3 border-t border-[var(--lg-border)] flex flex-col sm:flex-row sm:items-center justify-between gap-2.5">
                            {/* Hash chain linkage */}
                            <div className="flex items-center gap-1.5 flex-wrap font-mono text-[11px]">
                              <button
                                type="button"
                                onClick={() => copyToClipboard(entry.previousHash)}
                                title={`Previous SHA-256 hash: ${entry.previousHash} (click to copy)`}
                                className="px-2 py-0.5 rounded bg-white border border-[var(--lg-border)] text-[var(--lg-ink-secondary)] hover:border-[var(--lg-accent)] hover:text-[var(--lg-accent)] cursor-pointer transition-colors"
                              >
                                prev {entry.previousHash.slice(0, 8)}
                              </button>
                              <span className="text-[var(--lg-ink-muted)]" aria-hidden="true">â†’</span>
                              <button
                                type="button"
                                onClick={() => copyToClipboard(entry.entryHash)}
                                title={`Entry SHA-256 hash: ${entry.entryHash} (click to copy)`}
                                className="px-2 py-0.5 rounded bg-[var(--lg-accent-soft)] border border-[var(--lg-accent-border)] text-[var(--lg-accent)] hover:border-[var(--lg-accent)] cursor-pointer transition-colors"
                              >
                                {copiedId === entry.entryHash ? 'copied' : `hash ${entry.entryHash.slice(0, 8)}`}
                              </button>
                            </div>

                            {/* Category + Anomaly badge */}
                            <div className="flex items-center gap-1.5 flex-wrap">
                              <span className="inline-flex items-center gap-1 text-[11px] font-medium text-[var(--lg-ink)] bg-white border border-[var(--lg-border)] px-2 py-0.5 rounded">
                                <Tag className="h-3 w-3 text-[var(--lg-ink-muted)]" />
                                {entry.category ? entry.category.charAt(0).toUpperCase() + entry.category.slice(1).toLowerCase() : 'Pending'}
                              </span>
                              {entry.isAnomalous && (
                                <span
                                  className="inline-flex items-center gap-1 text-[11px] font-medium text-[var(--lg-warn)] bg-[var(--lg-warn-soft)] border border-[var(--lg-warn-border)] px-2 py-0.5 rounded"
                                  title={entry.anomalyReason || 'Flagged as anomalous'}
                                >
                                  <AlertTriangle className="h-3 w-3" />
                                  {entry.anomalyReason || 'Anomaly'}
                                </span>
                              )}
                            </div>
                          </div>
                        </article>
                      </li>
                    ))}
                  </ol>
                </div>
              )}
            </section>
          </div>
        </div>
      </main>

      {/* Anomaly & Risk Report Modal */}
      {reportOpen && (
        <div className="fixed inset-0 z-50 bg-[#16202A]/50 backdrop-blur-[2px] flex items-center justify-center p-4">
          <div className="bg-[var(--lg-surface)] border border-[var(--lg-border)] rounded-xl w-full max-w-2xl max-h-[88vh] flex flex-col overflow-hidden shadow-xl">
            <div className="h-[3px] bg-[var(--lg-accent)] w-full shrink-0" />
            <div className="px-6 py-4 border-b border-[var(--lg-border)] flex items-start justify-between gap-3 shrink-0">
              <div>
                <h3 className="text-[16px] font-semibold tracking-tight text-[var(--lg-ink)] flex items-center gap-2">
                  <FileText className="h-4.5 w-4.5 text-[var(--lg-accent)]" />
                  Anomaly and risk report
                </h3>
                <p className="text-[13px] text-[var(--lg-ink-secondary)] mt-0.5">
                  Rule-based anomaly flags paired with an optional Gemini executive summary.
                </p>
              </div>
              <button
                type="button"
                onClick={() => setReportOpen(false)}
                className="text-[var(--lg-ink-secondary)] hover:text-[var(--lg-ink)] p-1 rounded-md cursor-pointer"
                aria-label="Close report"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            <div className="px-6 py-3 bg-[var(--lg-canvas)] border-b border-[var(--lg-border)] flex items-center justify-between gap-3 flex-wrap shrink-0">
              <span className="text-[12px] font-medium text-[var(--lg-ink-secondary)]">Timeframe</span>
              <div className="flex gap-1.5">
                {['1h', '24h', '7d'].map((p) => (
                  <button
                    key={p}
                    type="button"
                    onClick={() => handleLoadReport(p)}
                    disabled={loadingReport}
                    className={`px-3 py-1 rounded-md text-[12px] font-medium cursor-pointer border transition-colors ${
                      reportSince === p
                        ? 'bg-[var(--lg-accent)] text-white border-[var(--lg-accent)]'
                        : 'bg-white text-[var(--lg-ink-secondary)] border-[var(--lg-border)] hover:text-[var(--lg-ink)]'
                    }`}
                  >
                    {p}
                  </button>
                ))}
              </div>
            </div>

            <div className="p-6 overflow-y-auto space-y-5">
              {loadingReport ? (
                <div className="py-12 flex flex-col items-center justify-center gap-2.5 text-[var(--lg-ink-secondary)]">
                  <Loader2 className="h-6 w-6 animate-spin text-[var(--lg-accent)]" />
                  <p className="text-[13px]">Generating risk report...</p>
                </div>
              ) : report ? (
                <>
                  <div className="grid grid-cols-1 sm:grid-cols-3 gap-3">
                    <div className="bg-[var(--lg-canvas)] border border-[var(--lg-border)] rounded-lg p-4">
                      <p className="text-[12px] text-[var(--lg-ink-secondary)]">Period</p>
                      <p className="text-[22px] font-semibold tracking-tight tabular-nums text-[var(--lg-ink)] mt-0.5">
                        {report.period}
                      </p>
                    </div>
                    <div className="bg-[var(--lg-canvas)] border border-[var(--lg-border)] rounded-lg p-4">
                      <p className="text-[12px] text-[var(--lg-ink-secondary)]">Total transfers</p>
                      <p className="text-[22px] font-semibold tracking-tight tabular-nums text-[var(--lg-ink)] mt-0.5">
                        {report.totalTransactions}
                      </p>
                    </div>
                    <div
                      className={`border rounded-lg p-4 ${
                        report.flaggedCount > 0
                          ? 'bg-[var(--lg-warn-soft)] border-[var(--lg-warn-border)]'
                          : 'bg-[var(--lg-accent-soft)] border-[var(--lg-accent-border)]'
                      }`}
                    >
                      <p className="text-[12px] text-[var(--lg-ink-secondary)]">Flagged anomalies</p>
                      <p
                        className={`text-[22px] font-semibold tracking-tight tabular-nums mt-0.5 ${
                          report.flaggedCount > 0 ? 'text-[var(--lg-warn)]' : 'text-[var(--lg-accent)]'
                        }`}
                      >
                        {report.flaggedCount}
                      </p>
                    </div>
                  </div>

                  <div className="bg-[var(--lg-canvas)] border border-[var(--lg-border)] rounded-lg p-4">
                    <p className="text-[12px] font-medium text-[var(--lg-accent)] mb-1.5">Executive summary</p>
                    <p className="text-[14px] text-[var(--lg-ink)] leading-relaxed">
                      {report.narrative ||
                        'No AI summary returned (GEMINI_API_KEY unset or unavailable). Rule-based counts below are live.'}
                    </p>
                  </div>

                  <div>
                    <p className="text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-2">Category breakdown</p>
                    {Object.keys(report.categoryBreakdown).length === 0 ? (
                      <p className="text-[13px] text-[var(--lg-ink-muted)]">No entries in this period.</p>
                    ) : (
                      <div className="flex flex-wrap gap-2">
                        {Object.entries(report.categoryBreakdown).map(([cat, count]) => (
                          <span
                            key={cat}
                            className="text-[12px] font-medium tabular-nums bg-white border border-[var(--lg-border)] text-[var(--lg-ink)] px-2.5 py-1 rounded-md"
                          >
                            {cat.charAt(0).toUpperCase() + cat.slice(1).toLowerCase()}: {count}
                          </span>
                        ))}
                      </div>
                    )}
                  </div>

                  <div>
                    <p className="text-[12px] font-medium text-[var(--lg-ink-secondary)] mb-2">Flagged entries</p>
                    {report.flaggedEntries.length === 0 ? (
                      <p className="text-[13px] text-[var(--lg-accent)] bg-[var(--lg-accent-soft)] border border-[var(--lg-accent-border)] rounded-lg p-3">
                        No anomalous transactions detected in this period.
                      </p>
                    ) : (
                      <div className="space-y-2">
                        {report.flaggedEntries.map((item) => (
                          <div
                            key={item.id}
                            className="bg-[var(--lg-warn-soft)] border border-[var(--lg-warn-border)] rounded-lg p-3.5 flex flex-col sm:flex-row sm:items-center justify-between gap-2"
                          >
                            <div className="min-w-0">
                              <p className="text-[13px] font-semibold text-[var(--lg-ink)] truncate">
                                {getAccountOwnerName(item.account)}
                              </p>
                              <div className="flex items-center gap-2 flex-wrap mt-0.5">
                                <span className="text-[12px] font-medium text-[var(--lg-warn)]">
                                  {item.reason || 'Anomaly'}
                                </span>
                                <code className="text-[11px] font-mono text-[var(--lg-ink-secondary)]">
                                  tx {item.transactionId.slice(-8)}
                                </code>
                              </div>
                            </div>
                            <span className="text-[14px] font-semibold tabular-nums text-[var(--lg-ink)] shrink-0">
                              {item.amount.toFixed(2)} {item.currency}
                            </span>
                          </div>
                        ))}
                      </div>
                    )}
                  </div>
                </>
              ) : (
                <p className="text-[13px] text-[var(--lg-ink-secondary)] text-center py-8">No report data loaded yet.</p>
              )}
            </div>
          </div>
        </div>
      )}

      {/* Footer */}
      <footer className="border-t border-[var(--lg-border)] bg-[var(--lg-surface)] py-3.5 px-4 sm:px-6 lg:px-8 mt-8">
        <div className="max-w-[1440px] mx-auto flex flex-col sm:flex-row items-center justify-between gap-2 text-[12px] text-[var(--lg-ink-secondary)]">
          <span>LedgerGrid â€” event-driven hash-chained ledger console</span>
          <span className="font-mono text-[11px] text-[var(--lg-ink-muted)]">
            Supabase PostgreSQL / Upstash Redis / SHA-256
          </span>
        </div>
      </footer>
    </div>
  )
}
