import React, {useState} from 'react';
import {
  KeyboardAvoidingView,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  TextInput,
  View,
} from 'react-native';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {SUBLINE, TAGLINE} from '../brand';
import {ActionCard} from '../components/ActionCard';
import {FadeSlideIn} from '../components/FadeSlideIn';
import {Glow} from '../components/Glow';
import {Logo} from '../components/Logo';
import {PermissionCard} from '../components/PermissionCard';
import {useCallStore} from '../core/callStore';
import {defaultName, useUiStore} from '../core/uiStore';
import {usePermissionGate} from '../permissions/usePermissionGate';
import {alpha, colors, radii, spacing, type as typeScale} from '../theme';

type DesignPreviewComponent = (props: {visible: boolean; onClose: () => void}) => React.JSX.Element;
// Dev-only: the require is dead code in release builds, so the module is stripped.
const DesignPreview: DesignPreviewComponent | null = __DEV__
  ? (require('../dev/DesignPreview') as {DesignPreview: DesignPreviewComponent}).DesignPreview
  : null;

export function HomeScreen() {
  const insets = useSafeAreaInsets();
  const name = useUiStore(s => s.displayName);
  const setName = useUiStore(s => s.setDisplayName);
  const [focused, setFocused] = useState(false);
  const [previewOpen, setPreviewOpen] = useState(false);
  const startHosting = useCallStore(s => s.startHosting);
  const startBrowsing = useCallStore(s => s.startBrowsing);
  const busy = useCallStore(s => s.busy);

  const gate = usePermissionGate(action => {
    const n = name.trim() || defaultName();
    setName(n);
    if (action === 'host') {
      startHosting(n);
    } else {
      startBrowsing();
    }
  });

  return (
    <KeyboardAvoidingView style={styles.flex}>
      <View pointerEvents="none" style={styles.glowWrap}>
        <Glow size={620} color={colors.teal} strength={0.035} />
      </View>
      <ScrollView
        contentContainerStyle={[
          styles.content,
          {
            paddingTop: insets.top + spacing.xl,
            paddingBottom: insets.bottom + spacing.xl,
            paddingLeft: insets.left + spacing.xl,
            paddingRight: insets.right + spacing.xl,
          },
        ]}
        keyboardShouldPersistTaps="handled">
        <FadeSlideIn style={styles.hero}>
          <Pressable
            accessibilityRole="header"
            onLongPress={__DEV__ ? () => setPreviewOpen(true) : undefined}
            delayLongPress={600}>
            <Logo size={72} wordmark />
          </Pressable>
          <Text style={styles.tagline}>{TAGLINE}</Text>
          <Text style={styles.subline}>{SUBLINE}</Text>
        </FadeSlideIn>

        <FadeSlideIn delay={80}>
          <Text style={styles.fieldLabel}>Your name</Text>
          <TextInput
            value={name}
            onChangeText={setName}
            onFocus={() => setFocused(true)}
            onBlur={() => setFocused(false)}
            style={[styles.input, focused && styles.inputFocused]}
            placeholder="Display name"
            placeholderTextColor={alpha(colors.muted, 0.6)}
            selectionColor={colors.amber}
            accessibilityLabel="Display name"
            maxLength={40}
            autoCorrect={false}
          />
          <Text style={styles.helper}>This is what the other phone sees</Text>
        </FadeSlideIn>

        {gate.block ? (
          <PermissionCard
            block={gate.block}
            onRetry={gate.retry}
            onSettings={gate.openSettings}
            onDismiss={gate.dismiss}
          />
        ) : null}

        <FadeSlideIn delay={160} style={styles.cards}>
          <ActionCard
            variant="primary"
            title="Host a call"
            subtitle="Wait for a nearby phone to join"
            onPress={() => !busy && gate.run('host')}
          />
          <ActionCard
            variant="secondary"
            title="Join a call"
            subtitle="Find a phone hosting on this Wi-Fi"
            onPress={() => !busy && gate.run('client')}
          />
        </FadeSlideIn>

        <Text style={styles.footer}>
          Everything stays on your local network. Both phones need to be on the same Wi-Fi.
        </Text>
      </ScrollView>
      {DesignPreview ? (
        <DesignPreview visible={previewOpen} onClose={() => setPreviewOpen(false)} />
      ) : null}
    </KeyboardAvoidingView>
  );
}

const styles = StyleSheet.create({
  flex: {flex: 1, backgroundColor: colors.ink},
  glowWrap: {
    position: 'absolute',
    top: -200,
    left: 0,
    right: 0,
    alignItems: 'center',
  },
  content: {flexGrow: 1, justifyContent: 'center', gap: spacing.xl},
  hero: {gap: spacing.md, paddingBottom: spacing.sm},
  tagline: {...typeScale.display, color: colors.sand, marginTop: spacing.lg},
  subline: {...typeScale.body, color: colors.muted},
  fieldLabel: {...typeScale.label, color: colors.sand, marginBottom: spacing.sm},
  input: {
    backgroundColor: colors.surface,
    borderWidth: 1.5,
    borderColor: alpha(colors.sand, 0.14),
    borderRadius: radii.button,
    color: colors.sand,
    fontSize: 17,
    minHeight: 56,
    paddingHorizontal: spacing.lg,
    paddingVertical: spacing.md,
  },
  inputFocused: {borderColor: colors.amber},
  helper: {...typeScale.caption, color: colors.muted, marginTop: spacing.sm},
  cards: {gap: spacing.md},
  footer: {...typeScale.caption, color: alpha(colors.muted, 0.85), textAlign: 'center'},
});
