import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';
import '../../l10n/l10n.dart';
import '../../state/android_features.dart';
import '../phone/android_shell_page.dart';
import '../shell/page_frame.dart';
import '../theme/app_icons.dart';
import 'direct_engine_settings.dart';
import 'settings_widgets.dart';
class RootAccessPage extends ConsumerWidget {
  const RootAccessPage({super.key});
  @override
  Widget build(BuildContext context, WidgetRef ref) {
    final l10n = context.l10n;
    return AppPage.list(
      title: l10n.phoneRootAccess,
      children: [
        if (ref.watch(androidSystemFeaturesProvider)) ...[const DirectEngineSettings(), const SizedBox(height: 24)],
        SettingsSection(
          title: l10n.androidShellTitle,
          children: [
            SettingsTile(
              key: const ValueKey('root-access-android-shell'),
              icon: AppIcons.terminal,
              title: l10n.androidShellTitle,
              subtitle: l10n.androidShellSubtitle,
              onTap: () => Navigator.of(context).push(
                MaterialPageRoute<void>(builder: (_) => const AndroidShellPage()),
              ),
            ),
          ],
        ),
      ],
    );
  }
}