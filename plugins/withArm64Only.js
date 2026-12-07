// Build only arm64-v8a: every modern Android phone, 4x less native compile time on EAS,
// and a smaller APK. (whisper.cpp is heavy C++; building 4 ABIs would be slow for no gain.)
const { withGradleProperties } = require('expo/config-plugins');

module.exports = function withArm64Only(config) {
  return withGradleProperties(config, (cfg) => {
    cfg.modResults = cfg.modResults.filter(
      (item) => !(item.type === 'property' && item.key === 'reactNativeArchitectures')
    );
    cfg.modResults.push({ type: 'property', key: 'reactNativeArchitectures', value: 'arm64-v8a' });
    return cfg;
  });
};
