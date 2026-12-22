import 'dart:js_interop';

@JS('MusicoWebAudio.setEffects')
external bool? _jsSetEffects(
  double bass,
  double reverb,
  double speed,
  double pitch,
  bool pitchEnabled,
  double eightD,
  double eightDSpeed,
  double eightDSpace,
);

@JS('MusicoWebAudio.exportWithEffects')
external JSPromise<JSString?>? _jsExportWithEffects(
  String url,
  String fileName,
  double bass,
  double reverb,
  double speed,
  double pitch,
  double eightD,
  double eightDSpeed,
  double eightDSpace,
);

Future<bool> syncWebAudioEffects({
  required double bass,
  required double reverb,
  required double speed,
  required double pitch,
  required bool pitchEnabled,
  required double eightD,
  required double eightDSpeed,
  required double eightDSpace,
}) async {
  try {
    return _jsSetEffects(
          bass,
          reverb,
          speed,
          pitch,
          pitchEnabled,
          eightD,
          eightDSpeed,
          eightDSpace,
        ) ??
        false;
  } catch (_) {
    return false;
  }
}

Future<String?> exportWebAudioWithEffects({
  required String url,
  required String fileName,
  required double bass,
  required double reverb,
  required double speed,
  required double pitch,
  required double eightD,
  required double eightDSpeed,
  required double eightDSpace,
}) async {
  try {
    final promise = _jsExportWithEffects(
      url,
      fileName,
      bass,
      reverb,
      speed,
      pitch,
      eightD,
      eightDSpeed,
      eightDSpace,
    );
    if (promise == null) return null;
    final res = await promise.toDart;
    return res?.toDart;
  } catch (_) {
    return null;
  }
}
