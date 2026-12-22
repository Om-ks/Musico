import AVFoundation
import Flutter
import UIKit

@main
@objc class AppDelegate: FlutterAppDelegate, FlutterImplicitEngineDelegate {
  private var currentBass: Double = 0.0
  private var currentReverb: Double = 0.0
  private var currentEightD: Double = 0.0
  private var currentEightDSpeed: Double = 1.0

  override func application(
    _ application: UIApplication,
    didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
  ) -> Bool {
    return super.application(application, didFinishLaunchingWithOptions: launchOptions)
  }

  func didInitializeImplicitFlutterEngine(_ engineBridge: FlutterImplicitEngineBridge) {
    GeneratedPluginRegistrant.register(with: engineBridge.pluginRegistry)

    if let registrar = engineBridge.pluginRegistry.registrar(forPlugin: "MusicoAudioEffects") {
      let effectsChannel = FlutterMethodChannel(
        name: "musico/audio_effects",
        binaryMessenger: registrar.messenger()
      )
      effectsChannel.setMethodCallHandler { [weak self] call, result in
        guard let self = self else {
          result(nil)
          return
        }
        switch call.method {
        case "setAudioEffects":
          let args = call.arguments as? [String: Any]
          self.currentBass = (args?["bass"] as? NSNumber)?.doubleValue ?? 0.0
          self.currentReverb = (args?["reverb"] as? NSNumber)?.doubleValue ?? 0.0
          self.currentEightD = (args?["eightD"] as? NSNumber)?.doubleValue ?? 0.0
          self.currentEightDSpeed = (args?["eightDSpeed"] as? NSNumber)?.doubleValue ?? 1.0
          // Note: Real-time AVPlayer MTAudioProcessingTap is not attached here yet;
          // values are stored and applied in offline export via AVAudioEngine.
          result([
            "bass": self.currentBass,
            "reverb": self.currentReverb,
            "eightD": self.currentEightD,
            "eightDSpeed": self.currentEightDSpeed,
            "liveTapAttached": false,
          ])
        case "releaseAudioEffects":
          self.currentBass = 0.0
          self.currentReverb = 0.0
          self.currentEightD = 0.0
          self.currentEightDSpeed = 1.0
          result(true)
        default:
          result(FlutterMethodNotImplemented)
        }
      }

      let filesChannel = FlutterMethodChannel(
        name: "musico/device_files",
        binaryMessenger: registrar.messenger()
      )
      filesChannel.setMethodCallHandler { call, result in
        switch call.method {
        case "saveToDownloads":
          guard let args = call.arguments as? [String: Any],
                let sourcePath = args["sourcePath"] as? String,
                let displayName = args["displayName"] as? String else {
            result(FlutterError(code: "BAD_ARGS", message: "Missing sourcePath or displayName", details: nil))
            return
          }
          let applyEffects = (args["applyEffects"] as? Bool) ?? false
          let bass = max(0.0, min(1.0, (args["bass"] as? NSNumber)?.doubleValue ?? 0.0))
          let reverb = max(0.0, min(1.0, (args["reverb"] as? NSNumber)?.doubleValue ?? 0.0))
          let speed = max(0.5, min(2.0, (args["speed"] as? NSNumber)?.doubleValue ?? 1.0))
          let pitch = max(0.5, min(2.0, (args["pitch"] as? NSNumber)?.doubleValue ?? 1.0))
          let eightD = max(0.0, min(1.0, (args["eightD"] as? NSNumber)?.doubleValue ?? 0.0))
          let eightDSpeed = max(0.5, min(2.0, (args["eightDSpeed"] as? NSNumber)?.doubleValue ?? 1.0))
          let eightDSpace = max(0.0, min(1.0, (args["eightDSpace"] as? NSNumber)?.doubleValue ?? 0.75))

          DispatchQueue.global(qos: .userInitiated).async {
            do {
              let exportedPath = try MusicoIosOfflineExporter.export(
                sourcePath: sourcePath,
                displayName: displayName,
                applyEffects: applyEffects,
                bass: bass,
                reverb: reverb,
                speed: speed,
                pitch: pitch,
                eightD: eightD,
                eightDSpeed: eightDSpeed,
                eightDSpace: eightDSpace
              )
              DispatchQueue.main.async {
                result(exportedPath)
              }
            } catch {
              DispatchQueue.main.async {
                result(FlutterError(code: "EXPORT_FAILED", message: error.localizedDescription, details: nil))
              }
            }
          }
        default:
          result(FlutterMethodNotImplemented)
        }
      }
    }
  }
}

/// Offline 16D binaural + bass + reverb + speed/pitch exporter for iOS using AVAudioEngine.
private enum MusicoIosOfflineExporter {
  static func export(
    sourcePath: String,
    displayName: String,
    applyEffects: Bool,
    bass: Double,
    reverb: Double,
    speed: Double,
    pitch: Double,
    eightD: Double,
    eightDSpeed: Double,
    eightDSpace: Double
  ) throws -> String {
    let docsDir = try FileManager.default.url(
      for: .documentDirectory,
      in: .userDomainMask,
      appropriateFor: nil,
      create: true
    )
    let srcUrl = URL(fileURLWithPath: sourcePath)
    let dstUrl = docsDir.appendingPathComponent(displayName)
    if FileManager.default.fileExists(atPath: dstUrl.path) {
      try FileManager.default.removeItem(at: dstUrl)
    }

    let hasEffects = applyEffects && (
      bass > 0.001 ||
      reverb > 0.001 ||
      eightD > 0.001 ||
      abs(speed - 1.0) > 0.001 ||
      abs(pitch - 1.0) > 0.001
    )

    if !hasEffects {
      try FileManager.default.copyItem(at: srcUrl, to: dstUrl)
      return dstUrl.path
    }

    let inputFile = try AVAudioFile(forReading: srcUrl)
    let sampleRate = inputFile.processingFormat.sampleRate
    guard let renderFormat = AVAudioFormat(
      commonFormat: .pcmFormatFloat32,
      sampleRate: sampleRate,
      channels: 2,
      interleaved: false
    ) else {
      throw NSError(domain: "MusicoExporter", code: -1, userInfo: [NSLocalizedDescriptionKey: "Could not create stereo render format"])
    }

    let engine = AVAudioEngine()
    let player = AVAudioPlayerNode()
    let timePitch = AVAudioUnitTimePitch()
    timePitch.rate = Float(speed)
    let pitchRatio = max(0.25, min(4.0, pitch / speed))
    timePitch.pitch = Float(max(-2400.0, min(2400.0, 1200.0 * log2(pitchRatio))))

    let effectiveBass = min(1.0, bass + (eightD > 0.001 ? eightDSpace * 0.14 : 0.0))
    let eq = AVAudioUnitEQ(numberOfBands: 1)
    let lowBand = eq.bands[0]
    lowBand.filterType = .lowShelf
    lowBand.frequency = 125.0
    lowBand.bandwidth = 0.8
    lowBand.gain = Float(effectiveBass > 0.001 ? effectiveBass * 14.0 : 0.0)
    lowBand.bypass = effectiveBass <= 0.001

    let effectiveReverb = max(reverb, eightD > 0.001 ? eightDSpace * 0.44 : 0.0)
    let reverbNode = AVAudioUnitReverb()
    reverbNode.loadFactoryPreset(.largeHall)
    reverbNode.wetDryMix = Float(min(100.0, effectiveReverb * 80.0))

    engine.attach(player)
    engine.attach(timePitch)
    engine.attach(eq)
    engine.attach(reverbNode)

    engine.connect(player, to: timePitch, format: inputFile.processingFormat)
    engine.connect(timePitch, to: eq, format: renderFormat)
    engine.connect(eq, to: reverbNode, format: renderFormat)
    engine.connect(reverbNode, to: engine.mainMixerNode, format: renderFormat)

    let maxFrames: AVAudioFrameCount = 4096
    try engine.enableManualRenderingMode(.offline, format: renderFormat, maximumFrameCount: maxFrames)
    try engine.start()

    player.scheduleFile(inputFile, at: nil)
    player.play()

    let outSettings: [String: Any] = [
      AVFormatIDKey: kAudioFormatMPEG4AAC,
      AVSampleRateKey: sampleRate,
      AVNumberOfChannelsKey: 2,
      AVEncoderBitRateKey: 192000,
    ]
    let outputFile = try AVAudioFile(
      forWriting: dstUrl,
      settings: outSettings,
      commonFormat: .pcmFormatFloat32,
      interleaved: false
    )

    guard let buffer = AVAudioPCMBuffer(pcmFormat: engine.manualRenderingFormat, frameCapacity: maxFrames) else {
      engine.stop()
      throw NSError(domain: "MusicoExporter", code: -2, userInfo: [NSLocalizedDescriptionKey: "Could not allocate render buffer"])
    }

    let tailFrames = effectiveReverb > 0.001 ? AVAudioFramePosition(sampleRate * 1.5) : 0
    let targetFrames = AVAudioFramePosition(Double(inputFile.length) / speed) + tailFrames
    var spatial = Musico16DProcessor(sampleRate: sampleRate, depth: eightD, speedMultiplier: eightDSpeed, space: eightDSpace)

    while engine.manualRenderingSampleTime < targetFrames {
      let remaining = targetFrames - engine.manualRenderingSampleTime
      let framesToRender = min(AVAudioFrameCount(max(1, remaining)), maxFrames)
      let status = try engine.renderOffline(framesToRender, to: buffer)
      switch status {
      case .success:
        if eightD > 0.001 {
          spatial.processStereo(buffer: buffer)
        }
        try outputFile.write(from: buffer)
      case .insufficientDataFromInputNode:
        continue
      case .cannotDoInCurrentContext:
        continue
      case .error:
        engine.stop()
        throw NSError(domain: "MusicoExporter", code: -3, userInfo: [NSLocalizedDescriptionKey: "Offline render failed"])
      @unknown default:
        engine.stop()
        throw NSError(domain: "MusicoExporter", code: -4, userInfo: [NSLocalizedDescriptionKey: "Unknown offline render status"])
      }
    }

    player.stop()
    engine.stop()
    return dstUrl.path
  }
}

/// 16D multi-orbit binaural surround processor matching Android MusicoEffectsAudioProcessor.
private struct Musico16DProcessor {
  private let sampleRate: Double
  private let depth: Double
  private let speedMultiplier: Double
  private let space: Double

  private var phaseMain: Double = 0.0
  private var phaseSub: Double = 0.0
  private var phaseElev: Double = 0.0

  private let bassLpAlpha: Double
  private let shadowAlpha: Double
  private let rearAlpha: Double
  private var subLpL: Double = 0.0
  private var subLpR: Double = 0.0
  private var shadowLpL: Double = 0.0
  private var shadowLpR: Double = 0.0
  private var rearLpL: Double = 0.0
  private var rearLpR: Double = 0.0

  private let itdMask: Int = 63
  private var itdBufL: [Double] = Array(repeating: 0.0, count: 64)
  private var itdBufR: [Double] = Array(repeating: 0.0, count: 64)
  private var itdIdx: Int = 0

  private let haasMask: Int = 1023
  private var haasBufL: [Double] = Array(repeating: 0.0, count: 1024)
  private var haasBufR: [Double] = Array(repeating: 0.0, count: 1024)
  private var haasIdx: Int = 0
  private let haasDelaySamples: Int

  init(sampleRate: Double, depth: Double, speedMultiplier: Double, space: Double) {
    self.sampleRate = max(8000.0, sampleRate)
    self.depth = max(0.0, min(1.0, depth))
    self.speedMultiplier = max(0.5, min(2.0, speedMultiplier))
    self.space = max(0.0, min(1.0, space))
    self.bassLpAlpha = 1.0 - exp(-2.0 * Double.pi * 135.0 / self.sampleRate)
    self.shadowAlpha = 1.0 - exp(-2.0 * Double.pi * 1850.0 / self.sampleRate)
    self.rearAlpha = 1.0 - exp(-2.0 * Double.pi * 2600.0 / self.sampleRate)
    self.haasDelaySamples = min(1000, max(16, Int(self.sampleRate * 0.015)))
  }

  mutating func processStereo(buffer: AVAudioPCMBuffer) {
    guard depth > 0.001,
          let channels = buffer.floatChannelData,
          buffer.format.channelCount >= 2 else { return }
    let left = channels[0]
    let right = channels[1]
    let count = Int(buffer.frameLength)

    let twoPi = Double.pi * 2.0
    let baseHz = 0.12 * speedMultiplier
    let dMain = twoPi * baseHz / sampleRate
    let dSub = twoPi * (baseHz * 0.5) / sampleRate
    let dElev = twoPi * (baseHz * 0.37) / sampleRate
    let maxItd = min(36.0, sampleRate * 0.00072)
    let widthBoost = 1.0 + 0.68 * depth
    let dryStagePull = 1.0 - 0.14 * space
    let sqrt2 = sqrt(2.0)

    for i in 0..<count {
      let inL = Double(left[i])
      let inR = Double(right[i])

      // Anchor 88% of sub-bass (<140 Hz) in center
      subLpL += bassLpAlpha * (inL - subLpL)
      subLpR += bassLpAlpha * (inR - subLpR)
      let subMono = 0.5 * (subLpL + subLpR)
      let hiL = inL - subLpL
      let hiR = inR - subLpR
      let ancL = hiL + subLpL * 0.12 + subMono * 0.88
      let ancR = hiR + subLpR * 0.12 + subMono * 0.88

      // Gentle +/-36% orbit pan + wide stereo + 0.72 ms ITD (matches reference 8D profile)
      let panRaw = 0.84 * sin(phaseMain) + 0.16 * sin(phaseSub)
      let pan = max(-1.0, min(1.0, panRaw * 0.36 * depth))
      let rearAmt = max(0.0, min(1.0, (-cos(phaseMain) * 0.5 + 0.5) * depth))
      let elevAmt = max(0.0, min(1.0, (0.5 + 0.5 * sin(phaseElev)) * depth))

      // Subtle stereo widening
      let mid = 0.5 * (ancL + ancR)
      let side = 0.5 * (ancL - ancR) * widthBoost
      let wL = (mid + side) * dryStagePull
      let wR = (mid - side) * dryStagePull

      // Constant-power pan
      let angle = (pan + 1.0) * 0.25 * Double.pi
      var pL = wL * cos(angle) * sqrt2
      var pR = wR * sin(angle) * sqrt2

      // Head shadow LP on opposite ear + subtle cross-ear room bleed
      shadowLpL += shadowAlpha * (pL - shadowLpL)
      shadowLpR += shadowAlpha * (pR - shadowLpR)
      let leftShadow = max(0.0, pan) * depth * 0.38
      let rightShadow = max(0.0, -pan) * depth * 0.38
      pL = pL * (1.0 - leftShadow) + shadowLpL * leftShadow + shadowLpR * (0.14 * depth)
      pR = pR * (1.0 - rightShadow) + shadowLpR * rightShadow + shadowLpL * (0.14 * depth)

      // Rear + elevation pinna darkening
      rearLpL += rearAlpha * (pL - rearLpL)
      rearLpR += rearAlpha * (pR - rearLpR)
      let pinnaMix = min(0.68, rearAmt * 0.48 + elevAmt * 0.20)
      pL = pL * (1.0 - pinnaMix) + rearLpL * pinnaMix
      pR = pR * (1.0 - pinnaMix) + rearLpR * pinnaMix

      // Fractional ITD ring buffer
      itdBufL[itdIdx] = pL
      itdBufR[itdIdx] = pR
      let dL = max(0.0, pan) * maxItd
      let dR = max(0.0, -pan) * maxItd
      let oL = readFrac(buf: itdBufL, writeIdx: itdIdx, mask: itdMask, delay: dL)
      let oR = readFrac(buf: itdBufR, writeIdx: itdIdx, mask: itdMask, delay: dR)
      itdIdx = (itdIdx + 1) & itdMask

      // 9 ms Haas opposite-ear reflection
      haasBufL[haasIdx] = oL
      haasBufR[haasIdx] = oR
      let rIdx = (haasIdx - haasDelaySamples) & haasMask
      let haasMix = 0.14 * depth
      let outL = oL + haasBufR[rIdx] * haasMix
      let outR = oR + haasBufL[rIdx] * haasMix
      haasIdx = (haasIdx + 1) & haasMask

      left[i] = Float(tanh(outL))
      right[i] = Float(tanh(outR))

      phaseMain += dMain
      if phaseMain >= twoPi { phaseMain -= twoPi }
      phaseSub += dSub
      if phaseSub >= twoPi { phaseSub -= twoPi }
      phaseElev += dElev
      if phaseElev >= twoPi { phaseElev -= twoPi }
    }
  }

  private func readFrac(buf: [Double], writeIdx: Int, mask: Int, delay: Double) -> Double {
    let i0 = Int(delay)
    let frac = delay - Double(i0)
    let a = buf[(writeIdx - i0) & mask]
    let b = buf[(writeIdx - i0 - 1) & mask]
    return a + (b - a) * frac
  }
}
