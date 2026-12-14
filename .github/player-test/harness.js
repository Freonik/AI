// Plays the AI plugin against a real (scripted) player: starts the Paper server prepared by run.sh (this process owns
// its console, so it types the commands and reads the answers), connects a mineflayer client and runs the scenarios.
// Each scenario prints one "METRICS {...}" JSON line and asserts with wide margins; a failed scenario is tried once
// more from a clean state before it counts as failed.
'use strict'

const { spawn } = require('child_process')
const fs = require('fs')
const path = require('path')
const mineflayer = require('mineflayer')
const { Vec3 } = require('vec3')

const ROOT = process.env.ROOT
const PORT = 25599
const NAME = 'Tester'
const CLIENT_VERSION = process.env.CLIENT_VERSION || '1.21.11'
const Y = -60 // standing height in the default flat world

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms))

// ------------------------------------------------------------------ the server

const log = fs.createWriteStream(path.join(ROOT, 'console.log'))
const lines = []
let serverExited = false
const server = spawn('java', ['-Xms1G', '-Xmx2G', '-jar', 'paper.jar', '--nogui'], { cwd: ROOT })
let partial = ''
function onOutput (chunk) {
  log.write(chunk)
  partial += chunk.toString('utf8')
  const parts = partial.split('\n')
  partial = parts.pop()
  for (const l of parts) lines.push(l.replace(/\x1b\[[0-9;]*m/g, '').replace(/\r$/, ''))
}
server.stdout.on('data', onOutput)
server.stderr.on('data', onOutput)
server.on('exit', code => { serverExited = true; console.log(`server exited (${code})`) })

function cmd (c) {
  if (!serverExited) server.stdin.write(c + '\n')
}

/** Waits for a console line matching re after line index `from`; returns the index of the line or -1. */
async function waitLine (re, ms, from = 0) {
  const end = Date.now() + ms
  for (;;) {
    for (let i = from; i < lines.length; i++) if (re.test(lines[i])) return i
    if (Date.now() > end || serverExited) return -1
    await sleep(100)
  }
}

/** Types a command and returns the console text that follows, once `until` matched (or after ms). */
async function query (c, until, ms = 5000) {
  const from = lines.length
  cmd(c)
  const i = await waitLine(until, ms, from)
  await sleep(300) // the rest of a multi-line answer
  return i < 0 ? '' : lines.slice(i).join('\n')
}

/** The player's reputation with a faction (by its display name), from /ai rep. */
async function rep (factionName) {
  const text = await query(`ai rep ${NAME}`, new RegExp(`Reputation of ${NAME}:`))
  const m = text.match(new RegExp(`${factionName}: (-?\\d+)`))
  return m ? Number(m[1]) : null
}

// ------------------------------------------------------------------ the player

let bot
const stats = { hurtBy: [], died: 0 }

async function connect () {
  bot = mineflayer.createBot({ host: '127.0.0.1', port: PORT, username: NAME, auth: 'offline', version: CLIENT_VERSION })
  bot.on('kicked', r => console.log('kicked:', JSON.stringify(r)))
  bot.on('error', e => console.log('client error:', e.message))
  bot.on('death', () => { stats.died++ })
  bot.on('entityHurt', (entity, source) => {
    if (entity === bot.entity) stats.hurtBy.push({ at: Date.now(), source: source ? source.name : null })
  })
  await new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error('the client did not spawn within 60 s')), 60_000)
    bot.once('spawn', () => { clearTimeout(t); resolve() })
    bot.once('end', r => { clearTimeout(t); reject(new Error('the connection ended: ' + r)) })
  })
  console.log(`client ${CLIENT_VERSION} joined as ${NAME}`)
}

/** The nearest bot of the plugin (a mannequin) the client can see. */
function nearestBot () {
  return bot.nearestEntity(e => e.name === 'mannequin')
}

async function waitFor (test, ms, step = 50) {
  const end = Date.now() + ms
  while (Date.now() < end) {
    if (test()) return true
    await sleep(step)
  }
  return test()
}

/** A fresh start: no bots, a clean reputation, full health, the given kit, standing at x 0 z (and the time stopped). */
async function reset (x, z, kit = []) {
  cmd('ai clear')
  cmd(`ai rep ${NAME} reset`)
  cmd(`clear ${NAME}`)
  cmd(`effect clear ${NAME}`)
  cmd(`attribute ${NAME} minecraft:knockback_resistance base set 0`)
  cmd('kill @e[type=!minecraft:player]')
  cmd(`tp ${NAME} ${x + 0.5} ${Y} ${z + 0.5} 0 0`)
  cmd(`effect give ${NAME} minecraft:instant_health 1 10 true`)
  cmd(`effect give ${NAME} minecraft:saturation 1 10 true`)
  for (const k of kit) cmd(`give ${NAME} ${k}`)
  await sleep(1500)
  await waitFor(() => bot.entity && Math.abs(bot.entity.position.x - (x + 0.5)) < 1 && bot.health >= 19, 5000)
  for (const item of bot.inventory.items()) {
    if (item.name.endsWith('_helmet') || item.name.endsWith('_chestplate') || item.name.endsWith('_leggings') ||
        item.name.endsWith('_boots')) {
      await bot.equip(item, item.name.endsWith('_helmet') ? 'head' : item.name.endsWith('_chestplate') ? 'torso'
        : item.name.endsWith('_leggings') ? 'legs' : 'feet').catch(() => {})
    }
  }
  const sword = bot.inventory.items().find(i => i.name.endsWith('_sword'))
  if (sword) await bot.equip(sword, 'hand').catch(() => {})
  stats.hurtBy = []
}

async function spawnBot (faction, x, z) {
  const from = lines.length
  cmd(`ai spawn ${faction} ${x} ${Y} ${z}`)
  if (await waitLine(new RegExp(`Spawned .* \\(${faction}\\)`), 5000, from) < 0) throw new Error(`/ai spawn ${faction} failed`)
  if (!await waitFor(() => nearestBot() !== null, 5000)) throw new Error('the client never saw the bot')
  return nearestBot()
}

/** One hit on the entity; resolves to whether the server reported it hurt within 400 ms. */
async function hitOnce (target) {
  let hurt = false
  const on = e => { if (e === target) hurt = true }
  bot.on('entityHurt', on)
  await bot.lookAt(target.position.offset(0, target.height * 0.8, 0), true)
  bot.attack(target)
  await waitFor(() => hurt, 400)
  bot.removeListener('entityHurt', on)
  return hurt
}

const KIT = ['diamond_sword', 'diamond_helmet', 'diamond_chestplate', 'diamond_leggings', 'diamond_boots']

// ------------------------------------------------------------------ the scenarios

/** (a) A player idling next to a bot of a non-hostile faction is left alone. */
async function idleNearLaw () {
  await reset(0, 0)
  await spawnBot('law', 3, 0)
  const health = bot.health
  await sleep(20_000)
  const byBot = stats.hurtBy.filter(h => h.source === 'mannequin').length
  const list = await query('ai list', /bots:/)
  const peaceful = /at peace/.test(list) && !/fighting/.test(list)
  return {
    metrics: { idleSeconds: 20, healthBefore: health, healthAfter: bot.health, hitsByBot: byBot, botAtPeace: peaceful },
    ok: byBot === 0 && bot.health >= health - 0.01 && peaceful
  }
}

/** (d) An insult in chat near a bot costs 20 with its faction. */
async function insult () {
  await reset(40, 0)
  await spawnBot('law', 46, 0)
  const before = await rep('The LAW')
  bot.chat('you are such a noob')
  await sleep(2000)
  const after = await rep('The LAW')
  return { metrics: { before, after, delta: after - before }, ok: before === 0 && after <= -15 && after >= -25 }
}

/**
 * (b) The player hits a law bot first: -40 with the law, the bot fights back. Then a duel to the end (or 90 s):
 * the player sprints in and hits at full charge, jumping for crits.
 */
async function firstHitAndDuel () {
  await reset(80, 0, KIT)
  const target = await spawnBot('law', 83, 0)
  const start = Date.now()
  const healthBefore = bot.health
  let landed = await hitOnce(target)
  for (let i = 0; !landed && i < 4; i++) { await sleep(700); landed = await hitOnce(target) }
  await sleep(1000)
  const repAfterHit = await rep('The LAW')

  // the duel
  const d = { swings: 1, hits: landed ? 1 : 0, crits: 0, dealt: 0, taken: 0, outcome: 'timeout' }
  let last = Date.now()
  let lastHealth = bot.health
  const deaths = stats.died
  const onHealth = () => {
    if (bot.health < lastHealth) d.taken += lastHealth - bot.health
    lastHealth = bot.health
  }
  bot.on('health', onHealth)
  d.taken += Math.max(0, healthBefore - bot.health)
  const botHealth = () => {
    const v = target.metadata && target.metadata[9]
    return typeof v === 'number' ? v : null
  }
  let seen = botHealth()
  const onMeta = e => {
    if (e !== target) return
    const h = botHealth()
    if (h !== null && seen !== null && h < seen) d.dealt += seen - h
    if (h !== null) seen = h
  }
  bot.on('entityUpdate', onMeta)
  let targetDead = false
  const onDead = e => { if (e === target) targetDead = true }
  bot.on('entityDead', onDead)
  let jumped = false
  while (Date.now() - start < 90_000) {
    if (stats.died > deaths) { d.outcome = 'player died'; break }
    if (targetDead || !bot.entities[target.id]) { d.outcome = 'bot died'; break }
    const dist = bot.entity.position.distanceTo(target.position)
    await bot.lookAt(target.position.offset(0, 1.5, 0), true)
    if (!jumped) {
      bot.setControlState('forward', dist > 2.2)
      bot.setControlState('sprint', dist > 2.2)
    }
    const charged = Date.now() - last >= 650
    if (charged && dist < 3.2) {
      const falling = !bot.entity.onGround && bot.entity.velocity.y < -0.05
      if (!jumped && bot.entity.onGround) {
        bot.setControlState('sprint', false) // a sprinting hit is never a crit
        bot.setControlState('forward', false)
        bot.setControlState('jump', true)
        jumped = true
      } else if (falling || Date.now() - last > 1300) {
        bot.setControlState('jump', false)
        d.swings++
        if (falling && !bot.getControlState('sprint')) d.crits++
        if (await hitOnce(target)) d.hits++
        last = Date.now()
        jumped = false
      }
    } else {
      bot.setControlState('jump', false)
    }
    await sleep(50)
  }
  bot.clearControlStates()
  bot.removeListener('health', onHealth)
  bot.removeListener('entityUpdate', onMeta)
  bot.removeListener('entityDead', onDead)
  d.timeToKillSeconds = d.outcome === 'timeout' ? null : Math.round((Date.now() - start) / 100) / 10
  d.dealt = Math.round(d.dealt * 10) / 10
  d.taken = Math.round(d.taken * 10) / 10
  d.hitsByBot = stats.hurtBy.filter(h => h.source === 'mannequin').length
  await sleep(2000) // respawn, if the player died
  return {
    metrics: { firstHitLanded: landed, repAfterFirstHit: repAfterHit, duel: d },
    ok: landed && repAfterHit !== null && repAfterHit <= -35 && repAfterHit >= -45 && (d.taken > 0 || d.hitsByBot > 0)
  }
}

/** Pillars `n` blocks straight up with the cobblestone in the hotbar; returns the blocks climbed. */
async function pillar (n) {
  const cobble = bot.inventory.items().find(i => i.name === 'cobblestone')
  await bot.equip(cobble, 'hand')
  const base = Math.floor(bot.entity.position.y)
  await bot.look(bot.entity.yaw, -Math.PI / 2, true)
  for (let tries = 0; tries < n * 3 && Math.floor(bot.entity.position.y) < base + n; tries++) {
    const y0 = Math.floor(bot.entity.position.y)
    const below = bot.blockAt(bot.entity.position.offset(0, -0.5, 0))
    bot.setControlState('jump', true)
    await waitFor(() => bot.entity.position.y > y0 + 1.1, 1500, 10)
    bot.setControlState('jump', false)
    try {
      await bot.placeBlock(below, new Vec3(0, 1, 0))
    } catch (e) {
      console.log('place:', e.message)
    }
    await waitFor(() => bot.entity.onGround, 2000)
    await sleep(150)
  }
  return Math.floor(bot.entity.position.y) - base
}

/**
 * (c) The player pillars up 3 blocks, hits a bot first from up there (-40), then again once the bot is after them and
 * stands below them (cheese, -10). Knockback is off for the player so the bot's hits don't throw them off the pillar.
 */
async function cheese () {
  await reset(120, 0, [...KIT, 'cobblestone 16'])
  cmd(`attribute ${NAME} minecraft:knockback_resistance base set 1`)
  const climbed = await pillar(3)
  const height = Math.round((bot.entity.position.y - Y) * 10) / 10
  const sword = bot.inventory.items().find(i => i.name.endsWith('_sword'))
  await bot.equip(sword, 'hand')
  const target = await spawnBot('law', 122, 0)
  await sleep(300)
  const first = await hitOnce(target)
  await sleep(800)
  const afterFirst = await rep('The LAW')
  let after = afterFirst
  let tries = 0
  // the bot jumps for crits: hit it while it stands on the ground, 3 blocks below
  for (; tries < 6 && after !== null && afterFirst !== null && after > afterFirst - 5; tries++) {
    await waitFor(() => bot.entities[target.id] && bot.entity.position.y - target.position.y > 2.6, 3000)
    await hitOnce(target)
    await sleep(700)
    after = await rep('The LAW')
  }
  return {
    metrics: { climbed, height, firstHitLanded: first,
      repAfterFirstHit: afterFirst, repAfterCheese: after, cheeseDelta: after - afterFirst, cheeseHits: tries },
    ok: climbed >= 3 && afterFirst !== null && after !== null && after - afterFirst <= -5 && after - afterFirst >= -15
  }
}

/** (e) After the fights the bots have learnt how the player fights, and which tactics worked against them. */
async function profile () {
  const text = await query(`ai profile ${NAME}`, new RegExp(`How ${NAME} fights|No fights with ${NAME}`))
  const m = text.match(/\((\d+)% sure, (\d+) fights, (\d+) won, (\d+) lost\):\s*\n?.*crits (\d+)%, shield (\d+)%, axe (\d+)%, spam-clicking (\d+)%/)
  // the duel's windows were scored: the law has a tactic for the player, with its expected score
  const t = text.match(/tactics of The LAW: (.*?best ([a-z -]+?) - .*\d+%.*)/)
  const metrics = m
    ? { sure: +m[1], fights: +m[2], won: +m[3], lost: +m[4], crits: +m[5], shield: +m[6], axe: +m[7], spam: +m[8],
        lawTactics: t ? t[1] : null }
    : { raw: text.slice(0, 400) }
  return { metrics, ok: !!m && metrics.fights >= 1 && metrics.sure > 0 && !!t }
}

/** (f) Soul Keepers attack on sight, whatever the reputation. */
async function soulKeepers () {
  await reset(160, 0, KIT)
  const start = Date.now()
  await spawnBot('soul_keepers', 166, 0)
  const hit = await waitFor(() => stats.hurtBy.some(h => h.source === 'mannequin'), 20_000, 100)
  const first = stats.hurtBy.find(h => h.source === 'mannequin')
  return {
    metrics: { attacked: hit, secondsToFirstHit: first ? Math.round((first.at - start) / 100) / 10 : null,
      hitsByBot: stats.hurtBy.filter(h => h.source === 'mannequin').length, health: bot.health },
    ok: hit
  }
}

/**
 * (g) A hostile player (two insults naming the LAW: -40) on the law's land, a law bot 18 blocks off and another 40
 * blocks off on the other side: the near one doesn't go in alone - the first hit comes with both bots near the player.
 */
async function gather () {
  await reset(200, 0, KIT)
  bot.chat('law noob')
  await sleep(1500)
  bot.chat('law trash')
  await sleep(1500)
  const repNow = await rep('The LAW')
  await spawnBot('law', 160, 0) // the far one first: the near one counts it when it spots the player
  await sleep(500)
  await spawnBot('law', 218, 0)
  const start = Date.now()
  let near = null
  let nearest = null
  const onHurt = (entity, source) => {
    if (entity !== bot.entity || near !== null || !source || source.name !== 'mannequin') return
    const bots = Object.values(bot.entities).filter(e => e.name === 'mannequin')
    near = bots.filter(e => e.position.distanceTo(bot.entity.position) < 12).length
    nearest = Math.min(...bots.map(e => Math.round(e.position.distanceTo(bot.entity.position) * 10) / 10))
  }
  bot.on('entityHurt', onHurt)
  await waitFor(() => near !== null, 40_000, 100)
  bot.removeListener('entityHurt', onHurt)
  return {
    metrics: { rep: repNow, secondsToFirstHit: near === null ? null : Math.round((Date.now() - start) / 100) / 10,
      botsNearAtFirstHit: near, nearestBot: nearest },
    ok: repNow !== null && repNow <= -30 && near !== null && near >= 2
  }
}

// ------------------------------------------------------------------ main

async function main () {
  if (await waitLine(/Done \(/, 600_000) < 0) throw new Error("the server didn't start")
  for (const p of ['ViaVersion', 'ViaBackwards', 'AI']) {
    const loaded = lines.some(l => new RegExp(`Enabling ${p} v`).test(l))
    console.log(`${p} enabled: ${loaded}`)
  }
  for (const g of ['spawn_mobs false', 'doMobSpawning false', 'advance_time false', 'doDaylightCycle false']) cmd(`gamerule ${g}`)
  cmd('whitelist off')
  cmd(`whitelist add ${NAME}`)
  cmd('time set noon')
  cmd('difficulty normal')
  for (let x = -16; x <= 192; x += 48) cmd(`forceload add ${x} -16 ${x + 32} 16`)
  await sleep(3000)
  await connect()
  await sleep(2000)

  const scenarios = [
    ['a', 'idle near a law bot: never attacked', idleNearLaw],
    ['d', 'insult in chat: -20', insult],
    ['b', 'first hit: -40, the bot fights back (duel)', firstHitAndDuel],
    ['c', 'pillar 3 up and hit: cheese -10', cheese],
    ['e', 'the profile learnt the fights', profile],
    ['f', 'Soul Keepers attack on sight', soulKeepers],
    ['g', 'two law bots gather before they attack a hostile player', gather]
  ]
  let failed = 0
  for (const [id, title, run] of scenarios) {
    let result
    for (let attempt = 1; attempt <= 2; attempt++) {
      try {
        result = await run()
      } catch (e) {
        result = { metrics: { error: e.message }, ok: false }
      }
      console.log('METRICS ' + JSON.stringify({ scenario: id, title, attempt, pass: result.ok, ...result.metrics }))
      if (result.ok) break
    }
    if (result.ok) {
      console.log(`::notice::(${id}) ${title}: passed ${JSON.stringify(result.metrics)}`)
    } else {
      failed++
      console.log(`::error::(${id}) ${title}: FAILED ${JSON.stringify(result.metrics)}`)
    }
  }
  return failed
}

let code = 1
main().then(failed => { code = failed ? 1 : 0 }, e => { console.log('::error::' + e.message) })
  .finally(async () => {
    try { bot && bot.quit() } catch (e) { }
    cmd('stop')
    await waitFor(() => serverExited, 60_000, 500)
    if (!serverExited) server.kill('SIGKILL')
    const errors = lines.filter(l => /Exception|Error/.test(l) && /cz\.ai|\[AI\]/i.test(l))
    if (errors.length) { console.log('::error::errors from the plugin in the log'); errors.forEach(l => console.log(l)); code = 1 }
    lines.filter(l => /\[AI\]|ViaVersion|ViaBackwards/.test(l)).slice(0, 80).forEach(l => console.log(l))
    if (code) console.log(lines.slice(-150).join('\n'))
    log.end()
    process.exit(code)
  })
