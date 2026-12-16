import React, {useEffect, useRef, useState} from 'react';
import {
  Keyboard,
  Modal,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  useWindowDimensions,
  View,
} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {useCallStore} from '../core/callStore';
import {normalizeRoomId, parsePort, validateManual} from '../core/validation';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';
import {Button} from './Button';
import {MONO} from './InfoRow';

type Props = {
  visible: boolean;
  initial: {address: string; port: string; roomId: string};
  onClose: () => void;
  onConnect: (target: {address: string; port: number; roomId: string}) => void;
};

type InputHandle = React.ComponentRef<typeof TextInput>;

function Field({
  label,
  error,
  ...input
}: {label: string; error?: string} & React.ComponentProps<typeof TextInput>) {
  const [focused, setFocused] = useState(false);
  return (
    <View style={styles.field}>
      <Text style={styles.label}>{label}</Text>
      <TextInput
        {...input}
        onFocus={() => setFocused(true)}
        onBlur={() => setFocused(false)}
        style={[styles.input, focused && styles.inputFocused, !!error && styles.inputError]}
        placeholderTextColor={alpha(colors.muted, 0.6)}
        selectionColor={colors.amber}
        accessibilityLabel={label}
        autoCorrect={false}
      />
      {error ? <Text style={styles.error}>{error}</Text> : null}
    </View>
  );
}

/** Bottom sheet to enter IP, port and room id by hand. */
export function ManualConnectSheet({visible, initial, onClose, onConnect}: Props) {
  const insets = useSafeAreaInsets();
  const pip = useCallStore(s => s.pictureInPicture);
  const [address, setAddress] = useState('');
  const [port, setPort] = useState('');
  const [roomId, setRoomId] = useState('');
  const [submitted, setSubmitted] = useState(false);
  const portRef = useRef<InputHandle>(null);
  const roomRef = useRef<InputHandle>(null);
  const {height: windowHeight} = useWindowDimensions();
  const [kbHeight, setKbHeight] = useState(0);

  // The Modal is its own window, so adjustResize may not shrink it: track the
  // keyboard ourselves and cap the sheet to the space above it.
  useEffect(() => {
    if (!visible) {
      setKbHeight(0);
      return;
    }
    const show = Keyboard.addListener('keyboardDidShow', e => setKbHeight(e.endCoordinates.height));
    const hide = Keyboard.addListener('keyboardDidHide', () => setKbHeight(0));
    return () => {
      show.remove();
      hide.remove();
    };
  }, [visible]);

  useEffect(() => {
    if (visible) {
      setAddress(initial.address);
      setPort(initial.port);
      setRoomId(normalizeRoomId(initial.roomId));
      setSubmitted(false);
    }
  }, [visible, initial]);

  const errors = validateManual({address, port, roomId});
  const valid = Object.keys(errors).length === 0;
  const show = (k: keyof typeof errors) => (submitted ? errors[k] : undefined);

  const submit = () => {
    setSubmitted(true);
    const p = parsePort(port);
    if (valid && p !== null) {
      onConnect({address: address.trim(), port: p, roomId: normalizeRoomId(roomId)});
    }
  };

  return (
    <Modal visible={visible && !pip} transparent animationType="slide" onRequestClose={onClose} statusBarTranslucent>
      <View style={[styles.backdrop, {paddingBottom: kbHeight}]}>
        <Pressable style={styles.dismissArea} onPress={onClose} accessibilityLabel="Close" />
        <View
          style={[
            styles.sheet,
            {paddingBottom: (kbHeight > 0 ? 0 : insets.bottom) + spacing.lg, maxHeight: Math.max(240, windowHeight - kbHeight - insets.top - spacing.lg)},
          ]}>
          <View style={styles.grabber} />
          <Text style={styles.title} accessibilityRole="header">
            Enter address manually
          </Text>
          <Text style={styles.lead}>Use the IP address, port and room ID shown on the host phone.</Text>
          <ScrollView
            keyboardShouldPersistTaps="handled"
            style={styles.scroll}
            contentContainerStyle={styles.fields}>
            <Field
              label="IP address"
              value={address}
              onChangeText={setAddress}
              placeholder="192.168.1.20"
              keyboardType="decimal-pad"
              returnKeyType="next"
              submitBehavior="submit"
              onSubmitEditing={() => portRef.current?.focus()}
              error={show('address')}
              maxLength={15}
            />
            <View style={styles.pair}>
              <View style={styles.portCol}>
                <Field
                  ref={portRef}
                  label="Port"
                  value={port}
                  onChangeText={t => setPort(t.replace(/\D/g, '').slice(0, 5))}
                  placeholder="47800"
                  keyboardType="number-pad"
                  returnKeyType="next"
                  submitBehavior="submit"
                  onSubmitEditing={() => roomRef.current?.focus()}
                  error={show('port')}
                />
              </View>
              <View style={styles.roomCol}>
                <Field
                  ref={roomRef}
                  label="Room ID"
                  returnKeyType="done"
                  onSubmitEditing={submit}
                  autoCorrect={false}
                  value={roomId}
                  onChangeText={t => setRoomId(normalizeRoomId(t))}
                  placeholder="ABC234"
                  autoCapitalize="characters"
                  error={show('roomId')}
                  maxLength={6}
                />
              </View>
            </View>
          </ScrollView>
          <Button label="Connect" onPress={submit} disabled={submitted && !valid} />
          <Button label="Cancel" variant="ghost" onPress={onClose} />
        </View>
      </View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  backdrop: {flex: 1, justifyContent: 'flex-end', backgroundColor: alpha(colors.ink, 0.75)},
  dismissArea: {flex: 1},
  sheet: {
    backgroundColor: colors.surface,
    borderTopLeftRadius: 28,
    borderTopRightRadius: 28,
    padding: spacing.xl,
    gap: spacing.md,
    width: '100%',
    maxWidth: 560,
    alignSelf: 'center',
  },
  grabber: {
    alignSelf: 'center',
    width: 40,
    height: 4,
    borderRadius: 2,
    backgroundColor: alpha(colors.sand, 0.2),
    marginBottom: spacing.sm,
  },
  title: {...typeScale.title, color: colors.sand},
  lead: {...typeScale.caption, fontSize: 14, color: colors.muted},
  scroll: {flexShrink: 1},
  fields: {gap: spacing.md, paddingVertical: spacing.sm},
  pair: {flexDirection: 'row', gap: spacing.md},
  portCol: {flex: 4},
  roomCol: {flex: 5},
  field: {gap: spacing.xs},
  label: {...typeScale.label, color: colors.sand},
  input: {
    backgroundColor: colors.ink,
    borderWidth: 1.5,
    borderColor: alpha(colors.sand, 0.14),
    borderRadius: radii.button,
    color: colors.sand,
    fontFamily: MONO,
    fontSize: 18,
    minHeight: 56,
    paddingHorizontal: spacing.lg,
  },
  inputFocused: {borderColor: colors.amber},
  inputError: {borderColor: colors.coral},
  error: {...typeScale.caption, color: colors.coral},
});
