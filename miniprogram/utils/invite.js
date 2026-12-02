const KEY = 'AVALON_PENDING_INVITE_ROOM_CODE';
let memoryCode = '';
let memoryRoot = null;
let memoryOnly = false;

function validRoomCode(value) {
  return typeof value === 'string' && /^\d{6}$/.test(value) ? value : '';
}
function validRoomRoot(value) {
  if (typeof value !== 'number' && (typeof value !== 'string' || !/^\d+$/.test(value))) return null;
  const id = Number(value);
  return Number.isSafeInteger(id) && id > 0 ? id : null;
}
function save(value, roomRootId) {
  const code = validRoomCode(value);
  if (!code) return false;
  memoryCode = code;
  memoryRoot = validRoomRoot(roomRootId);
  try { wx.setStorageSync(KEY, memoryRoot ? { code, roomRootId: memoryRoot } : code); memoryOnly = false; }
  catch (_) { memoryOnly = true; /* Keep intent through an in-app relaunch if storage is unavailable. */ }
  return true;
}
function read() {
  if (memoryOnly) return { code: memoryCode, roomRootId: memoryRoot };
  try {
    const value = wx.getStorageSync(KEY);
    return { code: validRoomCode(value?.code || value), roomRootId: validRoomRoot(value?.roomRootId) };
  } catch (_) { return { code: memoryCode, roomRootId: memoryRoot }; }
}
function get() { return read().code; }
function clear(expectedCode, expectedRoot) {
  const value = read();
  if (expectedCode && (value.code !== expectedCode || (expectedRoot !== undefined && value.roomRootId !== expectedRoot))) return;
  memoryCode = '';
  memoryRoot = null;
  try { wx.removeStorageSync(KEY); memoryOnly = false; }
  catch (_) { memoryOnly = true; }
}
function joinPath(code, roomRootId) {
  const query = validRoomRoot(roomRootId);
  return '/pages/join/join?roomCode=' + validRoomCode(code) + (query ? '&roomRootId=' + query : '');
}
function destinationOrHome() {
  const { code, roomRootId } = read();
  return code ? joinPath(code, roomRootId) : '/pages/index/index?recover=1';
}
module.exports = { KEY, validRoomCode, validRoomRoot, save, get, clear, joinPath, destinationOrHome };
