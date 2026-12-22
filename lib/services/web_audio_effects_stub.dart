// No-op stub for non-web platforms (Android, iOS, Desktop).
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
  return false;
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
  return null;
}
