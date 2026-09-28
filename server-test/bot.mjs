import assert from 'node:assert/strict'
import mineflayer from 'mineflayer'

// The probe plugin owns the authoritative counts. Mineflayer's window is only
// used to send real client clicks and locate the bottom-inventory raw slots.
const bot = mineflayer.createBot({
  host: '127.0.0.1',
  port: Number(process.env.BOT_PORT ?? 25565),
  username: 'SboTestBot',
  auth: 'offline',
  version: '1.21'
})

const TIMEOUT_MS = 15000
const RUN_TIMEOUT_MS = 120000
let finished = false
let nextCommandAt = 0

function withTimeout(promise, label, ms = TIMEOUT_MS) {
  let timer
  return Promise.race([
    promise,
    new Promise((_, reject) => {
      timer = setTimeout(() => reject(new Error(`${label} timed out after ${ms} ms`)), ms)
    })
  ]).finally(() => clearTimeout(timer))
}

function nextEvent(emitter, event, label) {
  return withTimeout(new Promise((resolve) => emitter.once(event, resolve)), label)
}

async function commandReply(command, prefix) {
  // Paper disconnects clients that send many test commands in a few ticks.
  const delay = Math.max(0, nextCommandAt - Date.now())
  if (delay) await new Promise((resolve) => setTimeout(resolve, delay))
  nextCommandAt = Date.now() + 1100
  const reply = withTimeout(new Promise((resolve) => {
    const onMessage = (message) => {
      const index = message.indexOf(prefix)
      if (index < 0) return
      bot.off('messagestr', onMessage)
      resolve(message.slice(index).trim())
    }
    bot.on('messagestr', onMessage)
  }), command)
  bot.chat(command)
  return reply
}

async function reset(scenario) {
  if (bot.currentWindow) await withTimeout(bot.closeWindow(bot.currentWindow), 'close window')
  const reply = await commandReply(`/sbotest reset ${scenario}`, 'SBO_RESET ')
  assert.equal(reply, `SBO_RESET ${scenario}`, `reset ${scenario} response`)
  await bot.waitForTicks(2)
}

async function snapshot(label, expected, totals) {
  // A chat command runs after the click packet on the server. Two ticks also
  // allow scheduled Paper inventory updates to finish before the probe reads.
  await bot.waitForTicks(2)
  const reply = await commandReply('/sbotest snapshot', 'SBO_SNAPSHOT ')
  const values = Object.fromEntries([...reply.matchAll(/([A-Za-z][A-Za-z0-9]*)=(-?\d+)/g)]
    .map(([, key, value]) => [key, Number(value)]))
  for (const key of ['boxes', 'boxStone', 'playerStone', 'cursorStone', 'droppedStone',
    'totalStone', 'boxDiamond', 'playerDiamond', 'cursorDiamond', 'totalDiamond',
    'boxSlot0Stone', 'boxSlot1Stone', 'boxSlot0Diamond', 'sourceSlot']) {
    assert.ok(Number.isInteger(values[key]), `${label}: missing ${key} in ${reply}`)
  }
  assert.equal(values.boxes, 1, `${label}: exactly one source box`)
  assert.equal(values.sourceSlot, 9, `${label}: source box stayed in player slot 9`)
  assert.equal(values.totalStone, totals.stone, `${label}: stone conservation`)
  assert.equal(values.totalDiamond, totals.diamond, `${label}: diamond conservation`)
  for (const [key, count] of Object.entries(expected)) {
    assert.equal(values[key], count, `${label}: ${key}`)
  }
  console.log(`PASS ${label}: ${reply}`)
  return values
}

async function openBox() {
  assert.equal(bot.currentWindow, null, 'player inventory must be open before opening box')
  const item = bot.inventory.slots[9]
  assert.ok(item?.name?.endsWith('shulker_box'), `player raw slot 9 has box (got ${item?.name})`)
  const opened = nextEvent(bot, 'windowOpen', 'shulker window open')
  await withTimeout(bot.clickWindow(9, 1, 0), 'right click box in player inventory')
  const window = await opened
  assert.equal(bot.currentWindow, window, 'shulker window is current')
  assert.equal(window.inventoryStart, 27, 'shulker box has 27 top slots')
  return window
}

async function click(label, slot, button, mode = 0) {
  await withTimeout(bot.clickWindow(slot, button, mode), label)
}

async function runCase(name, scenario, totals, actions) {
  console.log(`CASE ${name}`)
  await reset(scenario)
  await snapshot(`${name}/initial`, {}, totals)
  const window = await openBox()
  await actions(window, totals)
}

async function run() {
  await nextEvent(bot, 'spawn', 'bot spawn')

  await runCase('withdraw', 'base', { stone: 5, diamond: 3 }, async (_, totals) => {
    await click('take five stone', 0, 0)
    await snapshot('withdraw/left', { boxStone: 0, cursorStone: 5, boxSlot0Stone: 0 }, totals)
    await click('put one stone back', 0, 1)
    await snapshot('withdraw/right', { boxStone: 1, cursorStone: 4, boxSlot0Stone: 1 }, totals)
  })

  await runCase('deposit', 'base', { stone: 5, diamond: 3 }, async (window, totals) => {
    await click('pick up diamonds', window.inventoryStart + 1, 0)
    await snapshot('deposit/pickup', { playerDiamond: 0, cursorDiamond: 3 }, totals)
    await click('deposit one diamond', 1, 1)
    await snapshot('deposit/right', { boxDiamond: 1, cursorDiamond: 2 }, totals)
  })

  await runCase('shift-top-to-bottom', 'base', { stone: 5, diamond: 3 }, async (_, totals) => {
    await click('shift stone from box', 0, 0, 1)
    await snapshot('shift-top-to-bottom', { boxStone: 0, playerStone: 5, cursorStone: 0 }, totals)
  })

  await runCase('shift-bottom-to-top', 'base', { stone: 5, diamond: 3 }, async (window, totals) => {
    await click('shift diamonds into box', window.inventoryStart + 1, 0, 1)
    await snapshot('shift-bottom-to-top', { boxDiamond: 3, playerDiamond: 0, cursorDiamond: 0 }, totals)
  })

  await runCase('cursor-swap', 'base', { stone: 5, diamond: 3 }, async (window, totals) => {
    await click('pick up diamonds for swap', window.inventoryStart + 1, 0)
    await snapshot('cursor-swap/pickup', { playerDiamond: 0, cursorDiamond: 3 }, totals)
    await click('swap diamonds with stone', 0, 0)
    await snapshot('cursor-swap/swap', {
      boxStone: 0, boxDiamond: 3, boxSlot0Diamond: 3, cursorStone: 5, cursorDiamond: 0
    }, totals)
  })

  await runCase('hotbar-swap', 'hotbar', { stone: 5, diamond: 5 }, async (_, totals) => {
    await click('swap box slot with hotbar key 1', 0, 0, 2)
    await snapshot('hotbar-swap', {
      boxStone: 0, boxDiamond: 2, boxSlot0Diamond: 2,
      playerStone: 5, playerDiamond: 3, cursorStone: 0, cursorDiamond: 0
    }, totals)
  })

  await runCase('close-and-reopen', 'base', { stone: 5, diamond: 3 }, async (window, totals) => {
    await click('take stone before close', 0, 0)
    await click('put stone in player inventory', window.inventoryStart + 2, 0)
    await snapshot('close-and-reopen/before-close', { boxStone: 0, playerStone: 5, cursorStone: 0 }, totals)
    bot.closeWindow(window)
    await snapshot('close-and-reopen/after-close', { boxStone: 0, playerStone: 5, cursorStone: 0 }, totals)
    await openBox()
    await snapshot('close-and-reopen/after-reopen', { boxStone: 0, playerStone: 5, cursorStone: 0 }, totals)
  })

  await runCase('incident-audit', 'base', { stone: 5, diamond: 3 }, async (_, totals) => {
    await click('withdraw before incident', 0, 1)
    await click('restore before incident', 0, 0)
    await snapshot('incident-audit/restored', { boxStone: 5, cursorStone: 0 }, totals)
    const reply = await commandReply('/sbotest corrupt', 'SBO_CORRUPT ')
    assert.equal(reply, 'SBO_CORRUPT source-box')
    await click('click box after external mutation', 0, 0)
    await bot.waitForTicks(3)
    assert.equal(bot.currentWindow, null, 'invalid source closes the display')
    const after = await commandReply('/sbotest snapshot', 'SBO_SNAPSHOT ')
    assert.match(after, /totalStone=4(?:\s|$)/, 'probe mutation removed exactly one stone')
    console.log(`PASS incident-audit: ${after}`)
  })
}

function finish(error) {
  if (finished) return
  finished = true
  if (error) console.error(error.stack ?? error)
  else console.log('PASS all live server scenarios')
  try { bot.end() } catch { /* connection may already be closed */ }
  process.exitCode = error ? 1 : 0
  setTimeout(() => process.exit(), 1000).unref()
}

const runTimer = setTimeout(() => finish(new Error('Entire bot run timed out')), RUN_TIMEOUT_MS)
bot.on('error', (error) => finish(error))
bot.on('kicked', (reason) => finish(new Error(`Kicked: ${reason}`)))
bot.on('end', (reason) => {
  if (!finished) finish(new Error(`Connection ended: ${reason}`))
})

run().then(() => finish()).catch((error) => finish(error)).finally(() => clearTimeout(runTimer))
