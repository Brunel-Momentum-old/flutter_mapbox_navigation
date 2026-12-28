import AVFoundation
import MapboxNavigation

/// When the driver is over the limit: the sign goes red a little over it,
/// and a soft sound plays once when they are well over and stay there.
@available(iOS 14.0, *)
struct CarSpeeding {
    /// In km/h over the limit. GPS is a few out either way.
    static let red = 3.0
    static let sound = 10.0
    /// Well over for this long, before the sound.
    static let holds: TimeInterval = 3
    /// The limit has just dropped: time to slow down first.
    static let grace: TimeInterval = 8
    /// Never two sounds closer than this.
    static let quiet: TimeInterval = 60

    private(set) var isOver = false
    private var limit: CarSpeedSign.Limit?
    private var limitSince = Date.distantPast
    private var fastSince: Date?
    private var warned = false
    private var soundAt = Date.distantPast

    /// True when the sound should play. `speed` in metres a second, negative
    /// when not known.
    mutating func update(speed: Double, limit: CarSpeedSign.Limit?, at now: Date) -> Bool {
        if limit != self.limit {
            // Not the first one of a trip, which the driver is already in.
            if let old = self.limit, let new = limit, new.value < old.value { limitSince = now }
            self.limit = limit
        }
        guard let limit = limit, speed >= 0 else {
            isOver = false
            fastSince = nil
            return false
        }
        let over = speed * 3.6 - Double(limit.value) * (limit.metric ? 1 : 1.609344)
        isOver = over > (isOver ? 0 : Self.red)
        if !isOver { warned = false }
        guard over >= Self.sound else {
            fastSince = nil
            return false
        }
        let since = fastSince ?? now
        fastSince = since
        guard !warned, now.timeIntervalSince(since) >= Self.holds, now.timeIntervalSince(limitSince) >= Self.grace,
              now.timeIntervalSince(soundAt) >= Self.quiet else { return false }
        warned = true
        soundAt = now
        return true
    }
}

/// Two short soft notes, over whatever is playing and without pausing it.
@available(iOS 14.0, *)
final class CarSpeedSound: NSObject, AVAudioPlayerDelegate {
    private var player: AVAudioPlayer?
    private weak var voice: RouteVoiceController?

    /// Says nothing while the directions are being spoken.
    func play(beside voice: RouteVoiceController?) {
        guard voice?.speechSynthesizer.isSpeaking != true, player == nil else { return }
        self.voice = voice
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .voicePrompt, options: [.mixWithOthers])
            let player = try AVAudioPlayer(data: Self.notes)
            player.delegate = self
            guard player.play() else { return }
            self.player = player
        } catch {
            NSLog("flutter_mapbox_navigation: no speed sound (\(error))")
        }
    }

    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        self.player = nil
        guard voice?.speechSynthesizer.isSpeaking != true else { return }
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    /// A WAV file: 16 bit, one channel.
    static let notes: Data = {
        let rate = 22_050.0
        var samples: [Int16] = []
        for (pitch, seconds) in [(784.0, 0.13), (0.0, 0.05), (659.0, 0.2)] {
            let count = Int(rate * seconds)
            for i in 0..<count {
                let at = Double(i) / rate
                // Eased in and out, or each note clicks.
                let ease = min(1, at / 0.01, (seconds - at) / 0.06)
                samples.append(Int16(sin(2 * .pi * pitch * at) * max(0, ease) * 0.35 * Double(Int16.max)))
            }
        }
        var data = Data()
        func put<T: FixedWidthInteger>(_ value: T) { withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) } }
        let bytes = UInt32(samples.count * 2)
        data.append(contentsOf: Array("RIFF".utf8)); put(36 + bytes)
        data.append(contentsOf: Array("WAVEfmt ".utf8)); put(UInt32(16)); put(UInt16(1)); put(UInt16(1))
        put(UInt32(rate)); put(UInt32(rate) * 2); put(UInt16(2)); put(UInt16(16))
        data.append(contentsOf: Array("data".utf8)); put(bytes)
        samples.forEach { put($0) }
        return data
    }()
}
