import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

/// 屏幕坐标工具（v2.4.1）
///
/// 仿 FastStone Capture 的「屏幕十字」：一条横贯全屏的红线 + 一条竖线，
/// 交叉点就是要量的坐标。核心逻辑在 Android 原生（CrosshairView），
/// 是一个系统级悬浮窗 —— 切到其它 App 依然悬在最上方，手指拖动即可定位。
///
/// 本页只负责三件事：
///   1. 检查 / 申请「悬浮窗」权限（SYSTEM_ALERT_WINDOW，需用户手动授权）；
///   2. 启动 / 停止悬浮十字；
///   3. 实时显示当前 X / Y（通过 EventChannel 从原生推过来）。
///
/// 「固定退出方法」：悬浮窗右上角常驻一个红色「×」按钮，任何时候点它都能退出；
/// 本页的「停止」按钮也可以退出。退出后 App 退到后台不会残留悬浮窗。
class ScreenCrosshairPage extends StatefulWidget {
  const ScreenCrosshairPage({super.key});

  @override
  State<ScreenCrosshairPage> createState() => _ScreenCrosshairPageState();
}

class _ScreenCrosshairPageState extends State<ScreenCrosshairPage> {
  static const _ch = MethodChannel('studyhub/crosshair');
  static const _events = EventChannel('studyhub/crosshair/events');

  bool? _hasPermission;
  bool _running = false;
  int? _x;
  int? _y;
  StreamSubscription? _sub;

  @override
  void initState() {
    super.initState();
    _refreshPermission();
    _listenEvents();
  }

  Future<void> _listenEvents() async {
    _sub = _events.receiveBroadcastStream().listen((event) {
      if (!mounted) return;
      if (event is Map) {
        // 原生在 stop 时推 {"stopped": true}
        if (event['stopped'] == true) {
          setState(() {
            _running = false;
            _x = null;
            _y = null;
          });
          return;
        }
        final x = event['x'];
        final y = event['y'];
        if (x is num && y is num) {
          setState(() {
            _x = x.toInt();
            _y = y.toInt();
          });
        }
      }
    }, onError: (_) {});
  }

  Future<void> _refreshPermission() async {
    try {
      final ok = await _ch.invokeMethod<bool>('hasPermission') ?? false;
      if (mounted) setState(() => _hasPermission = ok);
    } on PlatformException {
      if (mounted) setState(() => _hasPermission = false);
    }
  }

  Future<void> _requestPermission() async {
    try {
      await _ch.invokeMethod('requestPermission');
    } on PlatformException {}
    // 从设置页返回后重新查一次
    await _refreshPermission();
  }

  Future<void> _start() async {
    if (_hasPermission != true) {
      await _requestPermission();
      return;
    }
    try {
      final ok = await _ch.invokeMethod<bool>('start') ?? false;
      if (mounted) {
        setState(() => _running = ok);
        if (!ok) {
          _toast('启动失败：请确认已授予「显示在其他应用上层」权限');
        } else {
          _toast('已启动：拖动十字定位，点右上角 × 退出');
          // 拉一次初始坐标
          _pullPosition();
        }
      }
    } on PlatformException catch (e) {
      _toast('启动失败：${e.message}');
    }
  }

  Future<void> _pullPosition() async {
    try {
      final pos = await _ch.invokeMethod<Map<dynamic, dynamic>>('getPosition');
      if (pos != null && mounted) {
        setState(() {
          final x = pos['x'];
          final y = pos['y'];
          if (x is num) _x = x.toInt();
          if (y is num) _y = y.toInt();
        });
      }
    } catch (_) {}
  }

  Future<void> _stop() async {
    try {
      await _ch.invokeMethod('stop');
    } on PlatformException {}
    if (mounted) {
      setState(() {
        _running = false;
        _x = null;
        _y = null;
      });
    }
  }

  Future<void> _recenter() async {
    try {
      await _ch.invokeMethod('recenter');
    } on PlatformException {}
  }

  void _toast(String s) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(s)));
  }

  @override
  void dispose() {
    _sub?.cancel();
    // 离开页面不停悬浮窗 —— 用户可能正是要切到别的 App 用它。
    // 想退出请点悬浮窗右上角的 ×（固定的退出方法）。
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Scaffold(
      appBar: AppBar(title: const Text('屏幕坐标')),
      body: ListView(
        padding: const EdgeInsets.fromLTRB(16, 16, 16, 28),
        children: [
          Container(
            padding: const EdgeInsets.all(14),
            decoration: BoxDecoration(
              color: scheme.primaryContainer.withValues(alpha: 0.5),
              borderRadius: BorderRadius.circular(12),
            ),
            child: Text(
              '仿 FastStone Capture 的屏幕十字：一条横线 + 一条竖线贯穿全屏，'
              '交叉点就是当前坐标。开启后切到其它 App 也能用，手指拖动十字即可定位，'
              '点悬浮窗右上角的红色「×」随时退出。',
              style: TextStyle(fontSize: 13, height: 1.7, color: scheme.onSurface),
            ),
          ),
          const SizedBox(height: 18),

          // 权限状态
          _StatusRow(
            icon: _hasPermission == true ? Icons.check_circle : Icons.warning_amber_rounded,
            color: _hasPermission == true ? Colors.green : Colors.orange,
            label: '悬浮窗权限',
            value: _hasPermission == null
                ? '检测中…'
                : (_hasPermission == true ? '已授予' : '未授予'),
          ),
          if (_hasPermission != true) ...[
            const SizedBox(height: 12),
            FilledButton.tonalIcon(
              onPressed: _requestPermission,
              icon: const Icon(Icons.settings_outlined),
              label: const Text('去授予悬浮窗权限'),
            ),
            const SizedBox(height: 6),
            Text(
              '点上面按钮会跳到系统设置，找到「学聚」打开「显示在其他应用上层」，'
              '再返回本页。',
              style: TextStyle(fontSize: 11.5, height: 1.6, color: scheme.onSurfaceVariant),
            ),
          ],
          const SizedBox(height: 20),

          // 实时坐标显示
          Card(
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 20, horizontal: 16),
              child: Row(
                children: [
                  Expanded(
                    child: _Coord(label: 'X 坐标', value: _x),
                  ),
                  Container(width: 1, height: 44, color: scheme.outlineVariant),
                  Expanded(
                    child: _Coord(label: 'Y 坐标', value: _y),
                  ),
                ],
              ),
            ),
          ),
          const SizedBox(height: 8),
          Text(
            '坐标为屏幕像素（含状态栏），原点在屏幕左上角。启动后拖动十字，这里会实时更新。',
            textAlign: TextAlign.center,
            style: TextStyle(fontSize: 11.5, height: 1.6, color: scheme.onSurfaceVariant),
          ),
          const SizedBox(height: 22),

          // 启动 / 停止
          _running
              ? FilledButton.icon(
                  onPressed: _stop,
                  icon: const Icon(Icons.stop_circle_outlined),
                  label: const Text('停止屏幕坐标'),
                  style: FilledButton.styleFrom(backgroundColor: scheme.error),
                )
              : FilledButton.icon(
                  onPressed: _start,
                  icon: const Icon(Icons.my_location),
                  label: const Text(_startLabel),
                ),
          const SizedBox(height: 10),
          OutlinedButton.icon(
            onPressed: _running ? _recenter : null,
            icon: const Icon(Icons.center_focus_strong),
            label: const Text('把十字移到屏幕中央'),
          ),
          const SizedBox(height: 24),

          Text(
            '使用步骤\n'
            '1. 首次使用先授予悬浮窗权限；\n'
            '2. 点「启动屏幕坐标」，画面上出现红色十字；\n'
            '3. 切到任意 App，按住屏幕拖动十字定位；\n'
            '4. 点悬浮窗右上角红色「×」，或回到本页点「停止」退出。',
            style: TextStyle(fontSize: 12.5, height: 1.9, color: scheme.onSurfaceVariant),
          ),
        ],
      ),
    );
  }

  String get _startLabel {
    if (_hasPermission == true) return '启动屏幕坐标';
    return '启动屏幕坐标（需先授权）';
  }
}

class _StatusRow extends StatelessWidget {
  final IconData icon;
  final Color color;
  final String label;
  final String value;
  const _StatusRow({
    required this.icon,
    required this.color,
    required this.label,
    required this.value,
  });

  @override
  Widget build(BuildContext context) {
    return Row(
      children: [
        Icon(icon, color: color, size: 22),
        const SizedBox(width: 10),
        Text(label, style: const TextStyle(fontSize: 14, fontWeight: FontWeight.w600)),
        const Spacer(),
        Text(value, style: TextStyle(fontSize: 13, color: color)),
      ],
    );
  }
}

class _Coord extends StatelessWidget {
  final String label;
  final int? value;
  const _Coord({required this.label, required this.value});

  @override
  Widget build(BuildContext context) {
    final scheme = Theme.of(context).colorScheme;
    return Column(
      children: [
        Text(label, style: TextStyle(fontSize: 12, color: scheme.onSurfaceVariant)),
        const SizedBox(height: 6),
        Text(
          value == null ? '—' : '$value',
          style: TextStyle(
            fontSize: 30,
            fontWeight: FontWeight.w700,
            color: value == null ? scheme.onSurfaceVariant : scheme.primary,
          ),
        ),
      ],
    );
  }
}
