export default {
  onLaunch(options) { console.log('[RE:Widget] launched', options || {}); },
  onShow(options) { console.log('[RE:Widget] shown', options || {}); },
  onHide() { console.log('[RE:Widget] hidden'); },
  onError(error) { console.error('[RE:Widget] runtime error', error); }
};
