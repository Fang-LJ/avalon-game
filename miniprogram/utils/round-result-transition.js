// Start the hold after setData has painted the board and count only foreground time.
const HOLD_MS = 500;

module.exports = {
  paintRoundScene(update, resultKey = '') {
    if (resultKey !== this.roundResultKey) {
      this.pauseRoundResult();
      this.roundResultKey = resultKey;
      this.roundResultRemaining = HOLD_MS;
      update = { ...update, resultVisible: false };
    }
    if (!resultKey || this.roundResultRender || (update.resultVisible ?? this.data.resultVisible)) {
      this.setData(update);
      return;
    }
    const render = {};
    this.roundResultRender = render;
    this.setData(update, () => {
      if (this.active === false || this.roundResultRender !== render) return;
      this.roundResultStartedAt = Date.now();
      this.roundResultTimer = setTimeout(() => {
        if (this.active === false || this.roundResultRender !== render) return;
        this.roundResultTimer = null;
        this.roundResultStartedAt = null;
        this.setData({ resultVisible: true }, () => {
          if (!this.data.spectator || this.active === false || this.roundResultRender !== render) return;
          this.spectatorResultTimer = setTimeout(() => {
            if (this.active !== false && this.roundResultRender === render) this.closeSpectatorResult();
          }, 2500);
        });
      }, this.roundResultRemaining);
    });
  },
  pauseRoundResult() {
    if (this.roundResultStartedAt != null)
      this.roundResultRemaining = Math.max(0, this.roundResultRemaining - (Date.now() - this.roundResultStartedAt));
    clearTimeout(this.roundResultTimer);
    clearTimeout(this.spectatorResultTimer);
    this.spectatorResultTimer = null;
    this.roundResultTimer = null;
    this.roundResultStartedAt = null;
    this.roundResultRender = null;
  },
  resetRoundResult() {
    this.pauseRoundResult();
    this.roundResultKey = '';
    this.lastActionBoard = null;
  },
};
