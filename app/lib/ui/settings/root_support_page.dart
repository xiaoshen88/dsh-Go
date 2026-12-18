// 「Root 支持」: the one page that explains and switches the app's optional root
// access. It is the first-run setup's root step (default: everything off) and the
// settings entry that reopens it; both write the same three switches.

import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter_riverpod/flutter_riverpod.dart';

import '../../l10n/l10n.dart';
import '../../runtime/runtime_bridge.dart';
import '../../runtime/runtime_state.dart';
import '../common/brief_notice.dart';
import '../onboarding/onboarding_scaffold.dart';
import 'settings_widgets.dart';

/// [onboarding] adds 跳过 / 继续 and the setup wording; settings shows the page
/// alone.
class RootSupportPage extends ConsumerStatefulWidget {
  const RootSupportPage({super.key, this.onboarding = false, this.onDone});

  final bool onboarding;
  final VoidCallback? onDone;

  @override
  ConsumerState<RootSupportPage> createState() => _RootSupportPageState();
}

class _RootSupportPageState extends ConsumerState<RootSupportPage> {
  bool _saving = false;
  bool _testing = false;
  RootCommandResult? _result;
  final _command = TextEditingController(text: 'id');
  List<String> _log = const [];

  @override
  void initState() {
    super.initState();
    unawaited(_loadLog());
  }

  @override
  void dispose() {
    _command.dispose();
    super.dispose();
  }

  Future<void> _loadLog() async {
    try {
      final entries = await ref.read(runtimeBridgeProvider).rootSupportLog();
      if (mounted) setState(() => _log = entries);
    } catch (_) {
      // No log yet: the page says so.
    }
  }

  Future<void> _write({bool? enabled, bool? bootStart, bool? daemon, bool? rootGuest}) async {
    final status = ref.read(localRuntimeProvider).status.rootSupport;
    setState(() => _saving = true);
    try {
      await ref.read(runtimeBridgeProvider).setRootSupport(
        enabled: enabled ?? status.enabled,
        bootStart: bootStart ?? status.bootStart,
        daemon: daemon ?? status.daemon,
        rootGuest: rootGuest ?? status.rootGuest,
      );
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.rootSupportChangeFailed);
    } finally {
      if (mounted) setState(() => _saving = false);
    }
  }

  Future<void> _run() async {
    final command = _command.text.trim();
    if (command.isEmpty) return;
    setState(() {
      _testing = true;
      _result = null;
    });
    try {
      final result = await ref.read(runtimeBridgeProvider).runRootCommand(command);
      if (mounted) setState(() => _result = result);
      unawaited(_loadLog());
    } catch (_) {
      if (mounted) showBriefNotice(context, context.l10n.rootSupportChangeFailed);
    } finally {
      if (mounted) setState(() => _testing = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final runtime = ref.watch(localRuntimeProvider);
    final status = runtime.status;
    final root = status.rootSupport;
    final l10n = context.l10n;
    final stopped = !status.phase.isBusy && status.phase != RuntimePhase.running;
    final busy = _saving || !runtime.loaded;
    final masterEnabled = !busy && (root.available || root.enabled);

    final body = ListView(
      padding: const EdgeInsets.fromLTRB(16, 8, 16, 24),
      children: [
        Text(l10n.rootSupportIntro, style: Theme.of(context).textTheme.bodyMedium),
        const SizedBox(height: 8),
        _Fact(icon: root.available ? Icons.check_circle_outline : Icons.info_outline,
            text: root.available ? l10n.rootSupportSuFound(root.suPath ?? 'su') : l10n.rootSupportNoSu),
        const SizedBox(height: 16),
        SettingsSwitchTile(
          title: l10n.rootSupportMaster,
          subtitle: l10n.rootSupportMasterHint,
          value: root.enabled,
          onChanged: masterEnabled ? (value) => unawaited(_write(enabled: value)) : null,
        ),
        if (root.enabled) ...[
          SettingsSwitchTile(
            title: l10n.rootSupportGuest,
            subtitle: stopped ? l10n.rootSupportGuestHint : l10n.rootSupportStopFirst,
            value: root.rootGuest,
            onChanged: stopped && !_saving ? (value) => unawaited(_write(rootGuest: value)) : null,
          ),
          SettingsSwitchTile(
            title: l10n.rootSupportBoot,
            subtitle: l10n.rootSupportBootHint,
            value: root.bootStart,
            onChanged: !_saving ? (value) => unawaited(_write(bootStart: value)) : null,
          ),
          SettingsSwitchTile(
            title: l10n.rootSupportDaemon,
            subtitle: l10n.rootSupportDaemonHint,
            value: root.daemon,
            onChanged: !_saving ? (value) => unawaited(_write(daemon: value)) : null,
          ),
          const SizedBox(height: 16),
          _Callout(title: l10n.rootSupportRiskTitle, lines: [
            l10n.rootSupportRiskGuest,
            l10n.rootSupportRiskFiles,
            l10n.rootSupportRiskBoot,
          ]),
          const SizedBox(height: 16),
          Text(l10n.rootSupportTestTitle, style: Theme.of(context).textTheme.titleSmall),
          const SizedBox(height: 4),
          Text(l10n.rootSupportTestHint, style: Theme.of(context).textTheme.bodySmall),
          const SizedBox(height: 8),
          Row(children: [
            Expanded(
              child: TextField(
                controller: _command,
                decoration: const InputDecoration(border: OutlineInputBorder(), isDense: true),
                onSubmitted: (_) => unawaited(_run()),
              ),
            ),
            const SizedBox(width: 8),
            FilledButton(
              onPressed: _testing ? null : () => unawaited(_run()),
              child: Text(_testing ? l10n.rootSupportTestRunning : l10n.rootSupportTestRun),
            ),
          ]),
          if (_result case final result?) ...[
            const SizedBox(height: 8),
            _Output(result: result),
          ],
          const SizedBox(height: 16),
          Text(l10n.rootSupportLogTitle, style: Theme.of(context).textTheme.titleSmall),
          const SizedBox(height: 4),
          if (_log.isEmpty)
            Text(l10n.rootSupportLogEmpty, style: Theme.of(context).textTheme.bodySmall)
          else
            _Log(lines: _log),
        ],
        if (widget.onboarding) ...[
          const SizedBox(height: 24),
          Text(l10n.rootSupportOnboardingNote, style: Theme.of(context).textTheme.bodySmall),
        ],
      ],
    );

    if (!widget.onboarding) {
      return Scaffold(
        appBar: AppBar(title: Text(l10n.rootSupportSettingsTitle)),
        body: body,
      );
    }
    return OnboardingScaffold(
      children: [
        Padding(
          padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
          child: Text(l10n.rootSupportTitle, style: Theme.of(context).textTheme.headlineSmall),
        ),
        Expanded(child: body),
        Padding(
          padding: const EdgeInsets.only(top: 8),
          child: Row(children: [
            TextButton(onPressed: widget.onDone, child: Text(l10n.rootSupportSkip)),
            const Spacer(),
            FilledButton(onPressed: widget.onDone, child: Text(l10n.rootSupportContinue)),
          ]),
        ),
      ],
    );
  }
}

class _Fact extends StatelessWidget {
  const _Fact({required this.icon, required this.text});

  final IconData icon;
  final String text;

  @override
  Widget build(BuildContext context) => Row(children: [
    Icon(icon, size: 18),
    const SizedBox(width: 8),
    Expanded(child: Text(text, style: Theme.of(context).textTheme.bodySmall)),
  ]);
}

class _Callout extends StatelessWidget {
  const _Callout({required this.title, required this.lines});

  final String title;
  final List<String> lines;

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Container(
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        color: scheme.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(12),
      ),
      child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
        Text(title, style: Theme.of(context).textTheme.titleSmall),
        const SizedBox(height: 6),
        for (final line in lines)
          Padding(
            padding: const EdgeInsets.only(bottom: 4),
            child: Text('· $line', style: Theme.of(context).textTheme.bodySmall),
          ),
      ]),
    );
  }
}

class _Output extends StatelessWidget {
  const _Output({required this.result});

  final RootCommandResult result;

  @override
  Widget build(BuildContext context) {
    final text = [
      'exit ${result.exitCode}${result.timedOut ? ' (timed out)' : ''}',
      if (result.output.trim().isNotEmpty) result.output.trim(),
    ].join('\n');
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(10),
      decoration: BoxDecoration(
        color: Theme.of(context).colorScheme.surfaceContainerHighest,
        borderRadius: BorderRadius.circular(10),
      ),
      child: SelectableText(text, style: const TextStyle(fontFamily: 'monospace', fontSize: 12)),
    );
  }
}

class _Log extends StatelessWidget {
  const _Log({required this.lines});

  final List<String> lines;

  @override
  Widget build(BuildContext context) => Container(
    width: double.infinity,
    padding: const EdgeInsets.all(10),
    decoration: BoxDecoration(
      color: Theme.of(context).colorScheme.surfaceContainerHighest,
      borderRadius: BorderRadius.circular(10),
    ),
    child: SelectableText(lines.join('\n'), style: const TextStyle(fontFamily: 'monospace', fontSize: 11)),
  );
}
