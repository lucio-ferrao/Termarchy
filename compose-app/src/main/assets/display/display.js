// The tablet display of Termarchy: the skiff sessions the phone sends, side by side, to be looked at, their history
// dragged with a finger and the letter's size pinched; a program that reads the mouse gets its wheel and clicks, and
// nothing is typed. The phone opens each tile's session at the tile's size; the screen comes as bytes, and the
// terminal's answers go back.
import { init, Terminal, FitAddon, CanvasRenderer } from '/ghostty-web.js';

const DEFAULT_FONT_SIZE = 13;
const MIN_FONT_SIZE = 8;
const MAX_FONT_SIZE = 32;
const FONT = '"JetBrains Mono", "Noto Sans Symbols 2", "Symbols Nerd Font Mono", monospace';
// Two tiles side by side in landscape; one above the other when upright, as many as fit this many rows.
const LANDSCAPE_TILES = 2;
const MIN_ROWS = 24;
const MAX_TILES = 3;
// Before the bytes, both ways: the tile's index and its generation.
const FRAME_HEADER = 5;
// How fast a let-go drag slows down (per millisecond), and where it stops (pixels per millisecond).
const GLIDE_DECAY = 0.996;
const GLIDE_STOP = 0.02;
// The lines a turn of the wheel scrolls in a program that takes it, so that it follows the finger.
const WHEEL_LINES = 3;
// A touch that moves less (pixels) and lasts less (milliseconds) is a tap.
const TAP_SLOP = 10;
const TAP_MS = 400;
const STATE_COLORS = { working: '#f9e2af', asking: '#f38ba8', ready: '#94e2d5', idle: '#a6e3a1' };

const tilesElement = document.getElementById('tiles');
const notice = document.getElementById('notice');
const encoder = new TextEncoder();
let tiles = [];
let socket = null;
let cell = null;
// The letter's size, pinched on this device and kept here.
let fontSize = clampFontSize(Number(localStorage.getItem('fontSize')) || DEFAULT_FONT_SIZE);

// The secret comes after # in the address; it is kept, for the page saved to the home screen.
const key = (() => {
  const given = location.hash.slice(1);
  if (given) localStorage.setItem('key', given);
  return given || localStorage.getItem('key');
})();

function clampFontSize(size) {
  return Math.max(MIN_FONT_SIZE, Math.min(MAX_FONT_SIZE, size));
}

function say(text) {
  notice.textContent = text || '';
  notice.style.display = text ? 'flex' : 'none';
}

// The size of a cell: a row as high as the font, as in a terminal, so that box drawing and the other glyphs that fill
// it join up. ghostty-web makes it as high as the letter M, and they overflow it.
function fontMetrics(fontSize, fontFamily) {
  const context = document.createElement('canvas').getContext('2d');
  context.font = `${fontSize}px ${fontFamily}`;
  const m = context.measureText('M');
  const ascent = m.fontBoundingBoxAscent ?? fontSize * 0.8;
  const descent = m.fontBoundingBoxDescent ?? fontSize * 0.2;
  return { width: Math.ceil(m.width), height: Math.ceil(ascent + descent), baseline: Math.ceil(ascent) };
}

CanvasRenderer.prototype.measureFont = function () {
  return fontMetrics(this.fontSize, this.fontFamily);
};

function wide() {
  return innerWidth >= innerHeight;
}

function tileCount() {
  if (wide()) return LANDSCAPE_TILES;
  return Math.max(1, Math.min(MAX_TILES, Math.floor(innerHeight / (MIN_ROWS * cell.height + 24))));
}

function makeTile(index) {
  const element = document.createElement('div');
  element.className = 'tile';
  element.innerHTML =
    '<div class="head"><span class="state"></span><span class="title"></span></div>' +
    '<div class="body"><div class="term"></div></div>';
  tilesElement.append(element);
  const tile = {
    index,
    element,
    title: element.querySelector('.title'),
    state: element.querySelector('.state'),
    holder: element.querySelector('.term'),
    generation: -1,
  };
  tile.term = new Terminal({
    fontSize,
    fontFamily: FONT,
    disableStdin: true,
    cursorBlink: false,
    theme: { background: '#000000' },
  });
  tile.fit = new FitAddon();
  tile.term.loadAddon(tile.fit);
  tile.term.open(tile.holder);
  if (tile.term.textarea) {
    tile.term.textarea.readOnly = true;
    tile.term.textarea.setAttribute('inputmode', 'none');
    tile.term.textarea.tabIndex = -1;
  }
  tile.term.onData((data) => answer(tile, data));
  return tile;
}

// The tile's own size in cells, which the phone gives its session.
function ownSize(tile) {
  const size = tile.fit.proposeDimensions();
  return size ? [size.cols, size.rows] : [80, 24];
}

// The session laid out at [columns]x[rows], scaled to fit the tile when another client leads it at another size.
function layOut(tile, columns, rows) {
  if (tile.term.cols !== columns || tile.term.rows !== rows) tile.term.resize(columns, rows);
  const [ownColumns, ownRows] = ownSize(tile);
  const scale = Math.min(1, ownColumns / columns, ownRows / rows);
  tile.holder.style.transform = scale < 1 ? `scale(${scale})` : '';
}

function layout() {
  tilesElement.classList.toggle('tall', !wide());
  const count = tileCount();
  if (count !== tiles.length) {
    tiles.forEach((tile) => {
      tile.term.dispose();
      tile.element.remove();
    });
    tiles = Array.from({ length: count }, (_, index) => makeTile(index));
    // new terminals are empty: connected again, the phone starts each tile afresh
    if (socket) {
      const old = socket;
      old.onclose = null;
      old.close();
      socket = null;
      connect();
      return;
    }
  }
  tiles.forEach((tile) => {
    const [columns, rows] = ownSize(tile);
    layOut(tile, columns, rows);
  });
  send(JSON.stringify({ type: 'tiles', sizes: tiles.map(ownSize) }));
}

function send(data) {
  if (socket && socket.readyState === WebSocket.OPEN) socket.send(data);
}

// What the terminal answers to the program (where the cursor is, what it is): to the session, as a terminal does.
function answer(tile, data) {
  if (tile.generation < 0) return;
  const bytes = encoder.encode(data);
  const frame = new Uint8Array(FRAME_HEADER + bytes.length);
  new DataView(frame.buffer).setUint32(1, tile.generation);
  frame[0] = tile.index;
  frame.set(bytes, FRAME_HEADER);
  send(frame);
}

function onMessage(event) {
  if (typeof event.data === 'string') {
    const message = JSON.parse(event.data);
    const tile = tiles[message.tile];
    if (!tile) return;
    if (message.type === 'tile') {
      if (message.gen !== tile.generation) {
        // another session, or none: a clean terminal at the tile's size
        tile.generation = message.gen;
        tile.term.reset();
        const [columns, rows] = ownSize(tile);
        layOut(tile, columns, rows);
      }
      tile.title.textContent = message.title || '';
      tile.state.style.background = STATE_COLORS[message.state] || 'transparent';
    } else if (message.type === 'size' && message.gen === tile.generation) {
      layOut(tile, message.cols, message.rows);
    } else if (message.type === 'reset' && message.gen === tile.generation) {
      // the screen comes again, as the tile takes the lead: without the first in the history
      tile.term.reset();
    }
    return;
  }
  const frame = new Uint8Array(event.data);
  if (frame.length <= FRAME_HEADER) return;
  const tile = tiles[frame[0]];
  if (!tile || new DataView(frame.buffer).getUint32(1) !== tile.generation) return;
  write(tile, frame.subarray(FRAME_HEADER));
}

// ghostty-web goes back to the bottom on every write: a tile whose history is being read stays where it is.
function write(tile, bytes) {
  const reading = tile.term.viewportY;
  if (!reading) {
    tile.term.write(bytes);
    return;
  }
  const before = tile.term.getScrollbackLength();
  tile.term.write(bytes);
  const after = tile.term.getScrollbackLength();
  tile.term.viewportY = Math.min(after, reading + after - before);
}

function setFontSize(size) {
  size = clampFontSize(size);
  if (size === fontSize) return;
  fontSize = size;
  localStorage.setItem('fontSize', String(size));
  cell = fontMetrics(fontSize, FONT);
  tiles.forEach((tile) => (tile.term.options.fontSize = fontSize));
  layout();
}

function tileAt(x, y) {
  return tiles.find((tile) => {
    const box = tile.element.getBoundingClientRect();
    return x >= box.left && x < box.right && y >= box.top && y < box.bottom;
  });
}

// [pixels] down the tile at [x], [y] (as a finger going down): older lines come into view. A program in the alternate
// screen that reads the mouse (Claude Code in fullscreen) keeps its own history: it gets the mouse wheel. Elsewhere
// the terminal's history moves.
function scrollTile(tile, pixels, x, y) {
  const wheel = Boolean(tile.term.wasmTerm?.isAlternateScreen()) && tile.term.hasMouseTracking();
  const step = wheel ? cell.height * WHEEL_LINES : cell.height;
  tile.carry = (tile.carry || 0) + pixels;
  const steps = Math.trunc(tile.carry / step);
  if (!steps) return;
  tile.carry -= steps * step;
  if (wheel) {
    turnWheel(tile, steps, x, y);
  } else {
    tile.term.scrollLines(-steps);
  }
}

// The mouse, for a program that reads it: the wheel and a click are all the tablet types into a session.
// [button] pressed ([press]) or let go over the cell at [x], [y] of the page, as the terminal encodes it.
function mouseEvent(tile, button, press, x, y) {
  const term = tile.term;
  const box = tile.holder.querySelector('canvas').getBoundingClientRect();
  const column = Math.max(1, Math.min(term.cols, Math.floor(((x - box.left) / box.width) * term.cols) + 1));
  const row = Math.max(1, Math.min(term.rows, Math.floor(((y - box.top) / box.height) * term.rows) + 1));
  if (term.getMode(1006)) return `\x1b[<${button};${column};${row}${press ? 'M' : 'm'}`;
  return `\x1b[M${String.fromCharCode(32 + (press ? button : 3), 32 + Math.min(column, 94), 32 + Math.min(row, 94))}`;
}

// [steps] of the mouse wheel over [x], [y], up for older lines when [steps] is positive.
function turnWheel(tile, steps, x, y) {
  answer(tile, mouseEvent(tile, steps > 0 ? 64 : 65, true, x, y).repeat(Math.abs(steps)));
}

// A tap: the left button pressed and let go there.
function click(tile, x, y) {
  if (!tile.term.hasMouseTracking()) return;
  answer(tile, mouseEvent(tile, 0, true, x, y) + mouseEvent(tile, 0, false, x, y));
}

// The touches: one finger drags a tile's history, and goes on gliding when let go, or taps it (a click for a program
// that reads the mouse); two pinch the letter's size.
function listenToTouches() {
  let drag = null;
  let pinch = null;
  let glide = 0;
  const distance = (touches) =>
    Math.hypot(touches[0].clientX - touches[1].clientX, touches[0].clientY - touches[1].clientY);
  const startGlide = (tile, velocity, x, y) => {
    let last = performance.now();
    const step = (now) => {
      const elapsed = now - last;
      last = now;
      velocity *= Math.pow(GLIDE_DECAY, elapsed);
      if (Math.abs(velocity) < GLIDE_STOP) return;
      scrollTile(tile, velocity * elapsed, x, y);
      glide = requestAnimationFrame(step);
    };
    glide = requestAnimationFrame(step);
  };
  tilesElement.addEventListener('touchstart', (event) => {
    cancelAnimationFrame(glide);
    if (event.touches.length === 2) {
      drag = null;
      pinch = { distance: distance(event.touches), scale: 1 };
    } else if (event.touches.length === 1 && !pinch) {
      const touch = event.touches[0];
      drag = {
        tile: tileAt(touch.clientX, touch.clientY),
        x: touch.clientX,
        y: touch.clientY,
        startY: touch.clientY,
        start: event.timeStamp,
        time: event.timeStamp,
        velocity: 0,
      };
    }
  }, { passive: false });
  tilesElement.addEventListener('touchmove', (event) => {
    event.preventDefault();
    if (pinch && event.touches.length >= 2) {
      // a preview while pinching; the letter changes when the fingers go
      pinch.scale = distance(event.touches) / pinch.distance;
      tilesElement.style.transform = `scale(${pinch.scale})`;
      return;
    }
    if (!drag || !drag.tile) return;
    const y = event.touches[0].clientY;
    drag.velocity = (y - drag.y) / Math.max(1, event.timeStamp - drag.time);
    scrollTile(drag.tile, y - drag.y, drag.x, y);
    drag.y = y;
    drag.time = event.timeStamp;
  }, { passive: false });
  const end = (event) => {
    if (pinch) {
      if (event.touches.length >= 2) return;
      tilesElement.style.transform = '';
      const scale = pinch.scale;
      pinch = null;
      setFontSize(Math.round(fontSize * scale));
      return;
    }
    if (drag && event.touches.length === 0) {
      const tap = Math.abs(drag.y - drag.startY) < TAP_SLOP && event.timeStamp - drag.start < TAP_MS;
      if (drag.tile && tap) click(drag.tile, drag.x, drag.y);
      else if (drag.tile) startGlide(drag.tile, drag.velocity, drag.x, drag.y);
      drag = null;
    }
  };
  tilesElement.addEventListener('touchend', end);
  tilesElement.addEventListener('touchcancel', end);
  // Safari zooms the page on its own pinch, past the viewport's user-scalable=no
  document.addEventListener('gesturestart', (event) => event.preventDefault());
  // a trackpad or a mouse wheel
  tilesElement.addEventListener('wheel', (event) => {
    event.preventDefault();
    const tile = tileAt(event.clientX, event.clientY);
    if (tile) scrollTile(tile, -event.deltaY, event.clientX, event.clientY);
  }, { passive: false });
}

function connect() {
  if (socket) return;
  socket = new WebSocket(`ws://${location.host}/ws?key=${encodeURIComponent(key)}`);
  socket.binaryType = 'arraybuffer';
  socket.onopen = () => {
    say('');
    // the phone starts each tile afresh
    tiles.forEach((tile) => (tile.generation = -1));
    layout();
  };
  socket.onmessage = onMessage;
  socket.onclose = () => {
    socket = null;
    say('Waiting for the phone…');
    setTimeout(connect, 2000);
  };
}

async function start() {
  if (!key) {
    say('Open the address the phone shows, with what comes after #.');
    return;
  }
  await document.fonts.load(`${fontSize}px "JetBrains Mono"`);
  await Promise.all([
    document.fonts.load(`${fontSize}px "Noto Sans Symbols 2"`),
    document.fonts.load(`${fontSize}px "Symbols Nerd Font Mono"`),
  ]).catch(() => {});
  await init();
  cell = fontMetrics(fontSize, FONT);
  layout();
  listenToTouches();
  let resizing = null;
  addEventListener('resize', () => {
    clearTimeout(resizing);
    resizing = setTimeout(layout, 300);
  });
  // back from the background (Safari asleep), the connection may be gone
  document.addEventListener('visibilitychange', () => {
    if (document.visibilityState === 'visible') connect();
  });
  connect();
}

start().catch((error) => say(`The display could not start: ${error.message}`));
