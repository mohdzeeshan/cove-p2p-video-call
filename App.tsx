import React from 'react';
import {StatusBar} from 'react-native';
import {SafeAreaProvider} from 'react-native-safe-area-context';
import {RootNavigator} from './src/navigation/RootNavigator';

// Dev-only design preview helper; the require is dead code in release builds.
const DevPreviewExit: (() => React.JSX.Element | null) | null = __DEV__
  ? (require('./src/dev/DesignPreview') as {DevPreviewExit: () => React.JSX.Element | null})
      .DevPreviewExit
  : null;

export default function App() {
  return (
    <SafeAreaProvider>
      <StatusBar barStyle="light-content" />
      <RootNavigator />
      {DevPreviewExit ? <DevPreviewExit /> : null}
    </SafeAreaProvider>
  );
}
