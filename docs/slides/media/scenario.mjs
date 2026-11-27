// SPDX-License-Identifier: Apache-2.0
// Runs the demo's cycle in a running sandbox and takes the decks' screenshots and the demo's video (R-SLD-15, D-248).
// Usage: node media/scenario.mjs <sandbox.env> <console FIFO> <sandbox log> <output directory>
// .github/scripts/ci-slides-media.sh starts the sandbox and calls it; for a trial run, PHASE_SECONDS shortens the phases,
// DRAIN_SECONDS the drain of each switch, LOAD_WORKERS sets the number of workers of the steady load,
// and PANELS picks the Grafana panels by name.
import { chromium } from 'playwright-chromium'
import { execFile } from 'node:child_process'
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'
import { promisify } from 'node:util'

const [envFile, fifo, sandboxLog, out] = process.argv.slice(2)
const env = Object.fromEntries(readFileSync(envFile, 'utf8').split('\n')
  .map(line => line.match(/^([A-Z_]+)='(.*)'$/)).filter(Boolean).map(m => [m[1], m[2]]))
const phaseSeconds = Number(process.env.PHASE_SECONDS ?? 120)
const drain = `${Number(process.env.DRAIN_SECONDS ?? 60)}s`
const loadWorkers = Number(process.env.LOAD_WORKERS ?? 3)
const run = promisify(execFile)
const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))
const log = message => console.log(`${new Date().toISOString()} ${message}`)

mkdirSync(join(out, 'demo'), { recursive: true })
mkdirSync(join(out, 'grafana'), { recursive: true })
mkdirSync(join(out, 'video'), { recursive: true })

// A minimal steady load until the load driver of its own spec exists: each worker logs in
// through the authorization code flow and refreshes its tokens, as an application does.
const realmUrl = `${env.PUBLIC_URL}/realms/${env.REALM}`
const redirectUri = 'https://app.example/callback'
const load = { running: true, logins: 0, refreshes: 0, errors: 0 }

function cookieHeader(jar) {
  return [...jar].map(([name, value]) => `${name}=${value}`).join('; ')
}

function keepCookies(jar, response) {
  for (const cookie of response.headers.getSetCookie()) {
    const [pair] = cookie.split(';')
    const index = pair.indexOf('=')
    jar.set(pair.slice(0, index), pair.slice(index + 1))
  }
}

async function login() {
  const jar = new Map()
  const auth = `${realmUrl}/protocol/openid-connect/auth?client_id=${env.CLIENT_ID}&response_type=code&scope=openid`
    + `&redirect_uri=${encodeURIComponent(redirectUri)}`
  let response = await fetch(auth, { redirect: 'manual' })
  // the realm logs in identity-first, as organizations need: the username on one form, the password on the next
  for (let form = 0; form < 3 && response.status === 200; form++) {
    keepCookies(jar, response)
    const action = (await response.text()).match(/id="kc-form-login"[^>]*action="([^"]+)"/)?.[1]?.replaceAll('&amp;', '&')
    if (!action) throw new Error('no login form')
    response = await fetch(action, {
      method: 'POST', redirect: 'manual',
      headers: { 'content-type': 'application/x-www-form-urlencoded', cookie: cookieHeader(jar) },
      body: new URLSearchParams({ username: env.TEST_USERNAME, password: env.TEST_PASSWORD, credentialId: '' })
    })
  }
  const code = new URL(response.headers.get('location') ?? 'x:', 'http://x').searchParams.get('code')
  if (!code) throw new Error(`no code, status ${response.status}`)
  return token({ grant_type: 'authorization_code', code, redirect_uri: redirectUri })
}

async function token(params) {
  const response = await fetch(`${realmUrl}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'content-type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({ ...params, client_id: env.CLIENT_ID, client_secret: env.CLIENT_SECRET })
  })
  if (!response.ok) throw new Error(`token ${params.grant_type}: ${response.status}`)
  return response.json()
}

async function worker() {
  while (load.running) {
    try {
      let tokens = await login()
      load.logins++
      for (let i = 0; i < 5 && load.running; i++) {
        await sleep(200)
        tokens = await token({ grant_type: 'refresh_token', refresh_token: tokens.refresh_token })
        load.refreshes++
      }
    } catch (e) {
      if (load.errors++ % 50 === 0) log(`load: ${e.message}`)
      await sleep(500)
    }
    await sleep(300)
  }
}

// The cycle's steps, with their times, for the Grafana panels and the decks' notes.
const steps = []
function step(name) {
  steps.push({ name, at: Date.now() })
  log(`step ${name}; load so far: ${load.logins} logins, ${load.refreshes} refreshes, ${load.errors} errors`)
}

async function sandbox(command, done, timeoutSeconds) {
  const start = readFileSync(sandboxLog, 'utf8').length
  appendFileSync(fifo, `${command}\n`)
  for (let waited = 0; waited < timeoutSeconds; waited++) {
    await sleep(1000)
    if (readFileSync(sandboxLog, 'utf8').slice(start).includes(done)) return
  }
  throw new Error(`the sandbox did not print '${done}' within ${timeoutSeconds} seconds of '${command}'`)
}

async function cutover(mode, drain) {
  const { stdout } = await run('dev/cutover.sh', [mode, drain], { cwd: '../..' })
  log(stdout.trim().split('\n').at(-1))
  for (let waited = 0; waited < 180; waited++) {
    const { stdout: status } = await run('dev/status.sh', [], { cwd: '../..' })
    if (new RegExp(`"mode"\\s*:\\s*"${mode}"`).test(status)) return
    await sleep(1000)
  }
  throw new Error(`the proxy did not reach mode ${mode}`)
}

// The demo's browser: the account console of the realm, through the proxy, as the audience sees it.
const browser = await chromium.launch()
// The account console on a small screen, so its text stays readable in a crop on a slide.
const accountView = { viewport: { width: 1024, height: 640 }, deviceScaleFactor: 2 }
const statusView = { viewport: { width: 1280, height: 800 }, deviceScaleFactor: 2 }
const context = await browser.newContext({
  ...accountView,
  recordVideo: { dir: join(out, 'video'), size: accountView.viewport }
})
const page = await context.newPage()

// The video shows the account console in light mode only: each dark screenshot comes from a context of its own with the same cookies, that records nothing.
async function shoot(target, name, ready, view) {
  await target.screenshot({ path: join(out, 'demo', `${name}-light.png`) })
  const dark = await browser.newContext({
    ...view, colorScheme: 'dark',
    storageState: await target.context().storageState()
  })
  try {
    const tab = await dark.newPage()
    await tab.goto(target.url())
    await ready(tab)
    await tab.screenshot({ path: join(out, 'demo', `${name}-dark.png`) })
  } finally {
    await dark.close()
  }
}

// The account console keeps polling on slow runners, so the network may never go idle: wait for its form instead.
async function accountShown(target = page) {
  await target.waitForSelector('#firstName', { timeout: 60_000 })
  await target.waitForLoadState('networkidle', { timeout: 5_000 }).catch(() => {})
}

async function loginShown(target = page) {
  await target.waitForSelector('#username')
}

async function statusShown(target = page) {
  await target.waitForLoadState('networkidle')
}

async function account(name) {
  await page.goto(env.ACCOUNT_URL)
  await accountShown()
  await shoot(page, name, accountShown, accountView)
}

// The status page in a context that records no video, as the video is of the account console only.
async function status(name) {
  const plain = await browser.newContext(statusView)
  try {
    const tab = await plain.newPage()
    await tab.goto(env.MANAGEMENT_URL)
    await statusShown(tab)
    await shoot(tab, name, statusShown, statusView)
  } finally {
    await plain.close()
  }
}

let failed = false
const workers = []
try {
  for (let i = 0; i < loadWorkers; i++) workers.push(worker())

  step('blue')
  await page.goto(env.ACCOUNT_URL)
  await loginShown()
  await shoot(page, '01-login', loginShown, accountView)
  await page.fill('#username', env.TEST_USERNAME)
  await page.click('#kc-login')
  await page.waitForSelector('#password')
  await page.fill('#password', env.TEST_PASSWORD)
  await page.click('#kc-login')
  await accountShown()
  await shoot(page, '02-account-blue', accountShown, accountView)
  await status('03-status-blue')
  await sleep(phaseSeconds * 1000)

  step('rebuild-green')
  await sandbox('rebuild-green', 'GREEN is running.', 600)
  step('green-running')
  await status('04-status-green-running')
  await sleep(phaseSeconds * 1000)

  step('switch-to-green')
  await cutover('GREEN', drain)
  step('green')
  await account('05-account-green')
  await status('06-status-green')
  await sleep(phaseSeconds * 1000)

  step('change-on-green')
  await page.fill('#lastName', 'Smith')
  await page.getByRole('button', { name: 'Save' }).click()
  await page.getByText('Your account has been updated').waitFor({ timeout: 30_000 })
  await account('07-account-green-changed')
  await sleep(phaseSeconds * 1000)

  step('rollback-to-blue')
  await cutover('BLUE', drain)
  step('blue-again')
  await account('08-account-blue-again')
  if (await page.inputValue('#lastName') !== 'Smith') throw new Error('BLUE does not show the last name changed on GREEN')
  await status('09-status-blue-again')
  await sleep(phaseSeconds * 1000)
  step('end')
} catch (e) {
  failed = true
  log(`scenario failed: ${e.stack}`)
} finally {
  load.running = false
  await Promise.all(workers)
  await context.close()
}

// Each chosen panel alone through Grafana's single-panel view, for the whole cycle, in both modes.
const panels = {
  'login-latency': 6, 'token-latency': 7, 'mode': 8, 'captured-items': 10,
  'delivery-attempts': 16, 'replication-lag': 18, 'queue': 20, 'held-requests': 23
}
const from = (steps[0]?.at ?? Date.now()) - 30_000
const to = (steps.at(-1)?.at ?? Date.now()) + 30_000
// The replication lag from just before the switch, so the second it takes while GREEN starts does not set the scale.
const fromSwitch = (steps.find(s => s.name === 'switch-to-green')?.at ?? from) - 30_000
const panelFrom = { 'replication-lag': fromSwitch }
// PANELS takes a comma-separated subset of the panels' names, or none, for a trial run
const chosen = process.env.PANELS === undefined ? Object.keys(panels)
  : process.env.PANELS.split(',').map(s => s.trim()).filter(Boolean)
const shots = chosen.flatMap(name => ['GREEN', 'BLUE'].flatMap(target => ['light', 'dark'].map(theme => ({ name, target, theme }))))
log('waiting for the last scrape')
// two of Prometheus' scrape intervals of 5 seconds
await sleep(shots.length ? 10_000 : 0)
// a narrow viewport at a high scale, so that the panel's text stays readable on a slide
const grafana = await browser.newContext({ viewport: { width: 720, height: 360 }, deviceScaleFactor: 3 })
async function panelWorker() {
  const panelPage = await grafana.newPage()
  for (let shot = shots.shift(); shot; shot = shots.shift()) {
    const { name, target, theme } = shot
    const url = `${env.GRAFANA_URL}/d-solo/switchyard/switchyard?orgId=1&panelId=${panels[name]}&from=${panelFrom[name] ?? from}&to=${to}`
      + `&var-target=${target}&theme=${theme}&timezone=utc&hideLogo=true`
    await panelPage.goto(url)
    await panelPage.waitForLoadState('networkidle')
    // older Grafana versions ignore hideLogo and show a badge over the panel's corner
    await panelPage.evaluate(() => {
      for (const el of document.querySelectorAll('body *')) {
        if (el.childElementCount < 4 && el.textContent.trim().startsWith('Powered by')) {
          let box = el
          while (box && !['absolute', 'fixed'].includes(getComputedStyle(box).position)) box = box.parentElement
          ;(box ?? el).style.display = 'none'
        }
      }
    })
    await sleep(1500)
    await panelPage.screenshot({ path: join(out, 'grafana', `${name}-${target.toLowerCase()}-${theme}.png`) })
  }
}
// four pages at once; Grafana renders each panel on its own
await Promise.all(Array.from({ length: 4 }, panelWorker))
await browser.close()

writeFileSync(join(out, 'steps.json'), JSON.stringify({ from, to, steps, load }, null, 2) + '\n')
log(`done: ${load.logins} logins, ${load.refreshes} refreshes, ${load.errors} errors`)
process.exit(failed ? 1 : 0)
