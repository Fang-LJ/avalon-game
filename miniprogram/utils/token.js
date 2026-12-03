const { getEnvironment } = require('./config');
const tokenKey = () => getEnvironment() === 'local' ? 'AVALON_LOCAL_GAME_TOKEN' : 'AVALON_GAME_TOKEN';
module.exports = {
  getToken: () => wx.getStorageSync(tokenKey()) || '',
  setToken: (token) => wx.setStorageSync(tokenKey(), token),
  clearToken: () => wx.removeStorageSync(tokenKey())
};
