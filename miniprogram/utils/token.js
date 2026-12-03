const notes = require('./game-notes');
const { getEnvironment } = require('./config');
const tokenKey = () => getEnvironment() === 'local' ? 'AVALON_LOCAL_GAME_TOKEN' : 'AVALON_GAME_TOKEN';
module.exports = {
  getToken: () => wx.getStorageSync(tokenKey()) || '',
  setToken(token) {
    const key = tokenKey();
    if (token !== wx.getStorageSync(key)) notes.clear();
    wx.setStorageSync(key, token);
  },
  clearToken() {
    notes.clear();
    wx.removeStorageSync(tokenKey());
  }
};
