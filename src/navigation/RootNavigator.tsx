import React, {useEffect} from 'react';
import {Alert, BackHandler, StyleSheet, View} from 'react-native';
import {
  createNavigationContainerRef,
  DarkTheme,
  NavigationContainer,
} from '@react-navigation/native';
import {createNativeStackNavigator} from '@react-navigation/native-stack';
import {NoticeToast} from '../components/NoticeToast';
import {PipView} from '../components/PipView';
import {useCallStore} from '../core/callStore';
import type {CallStore} from '../core/types';
import {CallScreen} from '../screens/CallScreen';
import {DiscoveryScreen} from '../screens/DiscoveryScreen';
import {HomeScreen} from '../screens/HomeScreen';
import {HostLobbyScreen} from '../screens/HostLobbyScreen';
import {IncomingScreen} from '../screens/IncomingScreen';
import {OutgoingScreen} from '../screens/OutgoingScreen';
import {RoomScreen} from '../screens/RoomScreen';
import {colors} from '../theme';
import {routeFor, type RouteName} from './routes';

export type RootStackParamList = Record<RouteName, undefined>;

const Stack = createNativeStackNavigator<RootStackParamList>();
const navRef = createNavigationContainerRef<RootStackParamList>();

const theme = {
  ...DarkTheme,
  colors: {...DarkTheme.colors, background: colors.ink, card: colors.ink, primary: colors.amber, text: colors.sand},
};

const selectRoute = (s: CallStore): RouteName => routeFor(s);

function syncRoute(route: RouteName) {
  if (!navRef.isReady()) {
    return;
  }
  if (navRef.getCurrentRoute()?.name !== route) {
    navRef.reset({index: 0, routes: [{name: route}]});
  }
}

/** Hardware back, decided by the screen currently shown. Returns true when handled. */
export function handleBack(s: CallStore): boolean {
  const route = routeFor(s);
  switch (route) {
    case 'Home':
      return false; // exit app
    case 'HostLobby':
      confirmStopHosting(s.stopHosting);
      return true;
    case 'Room':
      if (s.mode === 'host') {
        confirmStopHosting(s.stopHosting);
      } else {
        s.leaveRoom();
      }
      return true;
    case 'Discovery':
      if (s.phase === 'connecting') {
        s.leaveRoom();
      } else {
        s.stopBrowsing();
      }
      return true;
    case 'Outgoing':
      s.endCall();
      return true;
    case 'Incoming':
      return true; // no-op: answer or decline
    case 'Call':
      Alert.alert('End the call?', undefined, [
        {text: 'Stay', style: 'cancel'},
        {text: 'End call', style: 'destructive', onPress: () => useCallStore.getState().endCall()},
      ]);
      return true;
  }
}

function confirmStopHosting(stop: () => Promise<void>) {
  Alert.alert('Stop hosting?', 'Anyone connected will be disconnected.', [
    {text: 'Keep hosting', style: 'cancel'},
    {text: 'Stop hosting', style: 'destructive', onPress: () => stop()},
  ]);
}

export function RootNavigator() {
  const route = useCallStore(selectRoute);
  const pip = useCallStore(s => s.pictureInPicture);

  useEffect(() => {
    syncRoute(route);
  }, [route]);

  useEffect(() => {
    const sub = BackHandler.addEventListener('hardwareBackPress', () => handleBack(useCallStore.getState()));
    return () => sub.remove();
  }, []);

  return (
    <View style={styles.root}>
      <NavigationContainer ref={navRef} theme={theme} onReady={() => syncRoute(selectRoute(useCallStore.getState()))}>
        <Stack.Navigator
          initialRouteName={route}
          screenOptions={{
            headerShown: false,
            animation: 'fade',
            gestureEnabled: false,
            contentStyle: {backgroundColor: colors.ink},
          }}>
          <Stack.Screen name="Home" component={HomeScreen} />
          <Stack.Screen name="HostLobby" component={HostLobbyScreen} />
          <Stack.Screen name="Discovery" component={DiscoveryScreen} />
          <Stack.Screen name="Room" component={RoomScreen} />
          <Stack.Screen name="Outgoing" component={OutgoingScreen} />
          <Stack.Screen name="Incoming" component={IncomingScreen} />
          <Stack.Screen name="Call" component={CallScreen} />
        </Stack.Navigator>
      </NavigationContainer>
      {pip ? <PipView /> : <NoticeToast />}
    </View>
  );
}

const styles = StyleSheet.create({root: {flex: 1, backgroundColor: colors.ink}});
