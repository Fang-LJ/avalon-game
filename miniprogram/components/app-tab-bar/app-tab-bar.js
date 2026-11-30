Component({
  options: { styleIsolation: 'apply-shared' },
  properties: { active: String, v3: Boolean },
  data: {
    v3Icons: {
      index: { inactive: 'ui-v3-round2/d397d', active: 'ui-v3-round2/469dc' },
      history: { inactive: 'ui-v3-round2/704a9', active: 'ui-v3-round2/37192' },
      me: { inactive: 'ui-v3-round2/3bb5b', active: 'ui-v3/fe44b' },
    },
    tabs: [
      { key: 'index', icon: '⌂', label: '首页' },
      { key: 'history', icon: '◫', label: '战绩' },
      { key: 'me', icon: '●', label: '我的' },
    ],
  },
  methods: {
    open(e) {
      const key = e.currentTarget.dataset.key;
      if (key !== this.data.active)
        wx.reLaunch({ url: `/pages/${key}/${key}` });
    },
  },
});
