// Only /my-role chooses a role card during a live game.
const { ROLE_NAMES, roleConfig } = require('./presentation');
const CARD_BASE = require('./config').getConfig().cardBaseUrl;
const CARDS = {
  roles: {
    MERLIN: `${CARD_BASE}/roles/merlin.png`,
    PERCIVAL: `${CARD_BASE}/roles/percival.png`,
    LOYAL_SERVANT: `${CARD_BASE}/roles/loyal-servant.png`,
    MORGANA: `${CARD_BASE}/roles/morgana.png`,
    ASSASSIN: `${CARD_BASE}/roles/assassin.png`,
    MINION: `${CARD_BASE}/roles/minion.png`,
    MORDRED: `${CARD_BASE}/roles/mordred.png`,
    OBERON: `${CARD_BASE}/roles/oberon.png`,
  },
  loyal: {
    MALE: `${CARD_BASE}/roles/loyal-servant-male.png`,
    FEMALE: `${CARD_BASE}/roles/loyal-servant-female.png`,
  },
  actions: {
    SUCCESS: `${CARD_BASE}/actions/mission-success.png`,
    FAIL: `${CARD_BASE}/actions/mission-fail.png`,
    APPROVE: `${CARD_BASE}/actions/approve.png`,
    REJECT: `${CARD_BASE}/actions/reject.png`,
  },
  special: {
    LADY_OF_THE_LAKE: `${CARD_BASE}/special/lady-of-the-lake.png`,
    ASSASSINATE: `${CARD_BASE}/special/assassinate.png`,
    GOOD_VICTORY: `${CARD_BASE}/special/good-victory.png`,
    EVIL_VICTORY: `${CARD_BASE}/special/evil-victory.png`,
    GENERIC_EMBLEM: `${CARD_BASE}/special/generic-emblem.png`,
  },
  back: {
    ROLE: `${CARD_BASE}/back/role-back.png`,
    ACTION: `${CARD_BASE}/back/action-back.png`,
  },
};
Object.values(CARDS).forEach(Object.freeze);
Object.freeze(CARDS);

function lookup(group, type, fallback) {
  return Object.prototype.hasOwnProperty.call(group, type) ? group[type] : fallback;
}

// Use only public seat/configuration data. Ranking the actual loyal servants would reveal clues about other seats.
function roleCard(code, seatNo, playerCount) {
  if (code !== 'LOYAL_SERVANT') return lookup(CARDS.roles, code, CARDS.back.ROLE);
  const loyalCount = roleConfig(playerCount).LOYAL_SERVANT;
  if (loyalCount === 1) return CARDS.loyal.MALE;
  if (loyalCount > 1 && Number.isInteger(seatNo) && seatNo >= 1 && seatNo <= playerCount)
    return seatNo % 2 === 0 ? CARDS.loyal.FEMALE : CARDS.loyal.MALE;
  return CARDS.roles.LOYAL_SERVANT;
}

function settledRoleCard(players, playerId, playerCount) {
  const player = players?.find(item => item.playerId === Number(playerId));
  if (!player || !Object.prototype.hasOwnProperty.call(CARDS.roles, player.roleCode)) return null;
  return { title: ROLE_NAMES[player.roleCode], front: roleCard(player.roleCode, player.seatNo, playerCount), back: CARDS.back.ROLE };
}

module.exports = {
  CARD_BASE,
  CARDS,
  roleCard,
  settledRoleCard,
  actionCard: (type) => lookup(CARDS.actions, type, CARDS.back.ACTION),
  specialCard: (type) => lookup(CARDS.special, type, CARDS.special.GENERIC_EMBLEM),
};
