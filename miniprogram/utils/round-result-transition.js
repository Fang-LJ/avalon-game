// Start the hold after setData has painted the board and count only foreground time.
const HOLD_MS = 500;
const FORCED_RESULT_MS = 1500;

module.exports = {
  paintRoundScene(update, resultKey = '') {
    if (resultKey !== this.roundResultKey) {
      this.pauseRoundResult();
      this.roundResultKey = resultKey;
      this.forcedResultDeadline = null;
      this.roundResultRemaining = HOLD_MS;
      update = { ...update, resultVisible: false };
    }
    if (!resultKey || this.roundResultRender) {
      this.setData(update);
      return;
    }
    const alreadyVisible = update.resultVisible ?? this.data.resultVisible;
    const render = {};
    this.roundResultRender = render;
    this.setData(update, () => {
      if (this.active === false || this.roundResultRender !== render) return;
      if (alreadyVisible) {
        const kind = this.data.sceneResult;
        if (kind === 'vote' || (kind === 'mission' && this.spectatorMissionShownKey === this.data.missionResultKey))
          this.scheduleSpectatorClose(kind, render);
        return;
      }
      this.roundResultStartedAt = Date.now();
      this.roundResultTimer = setTimeout(() => {
        if (this.active === false || this.roundResultRender !== render) return;
        this.roundResultTimer = null;
        this.roundResultStartedAt = null;
        this.setData({ resultVisible: true }, () => {
          if (this.data.sceneResult === 'vote') this.scheduleSpectatorClose('vote', render);
        });
      }, this.roundResultRemaining);
    });
  },
  scheduleSpectatorClose(kind, render = this.roundResultRender) {
    const forced = kind === 'vote' && this.data.voteResult?.forced === true;
    if ((!forced && !this.data.spectator) || this.active === false || !render || this.roundResultRender !== render ||
        this.data.sceneResult !== kind || this.spectatorResultTimer != null) return;
    if (forced) this.forcedResultDeadline ??= Date.now() + FORCED_RESULT_MS;
    this.spectatorResultTimer = setTimeout(() => {
      this.spectatorResultTimer = null;
      if (this.active === false || this.roundResultRender !== render) return;
      if (forced) this.closeVoteResult();
      else this.closeSpectatorResult(kind);
    }, forced ? Math.max(0, this.forcedResultDeadline - Date.now()) : 2500);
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
    this.forcedResultDeadline = null;
    this.spectatorMissionShownKey = '';
    this.lastActionBoard = null;
  },
};
