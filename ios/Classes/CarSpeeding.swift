import AVFoundation
import MapboxNavigation

/// When the driver is over the limit: the sign goes red a little over it,
/// and three high beeps play once when they are well over and stay there.
@available(iOS 14.0, *)
struct CarSpeeding {
    /// The driver's own choices, made on the phone.
    struct Settings: Equatable {
        var isOn = true
        /// In km/h over the limit. GPS is a few out either way.
        var red = 3.0
        var sounds = true
        var sound = 10.0
        /// Well over for this long, before the sound.
        var holds: TimeInterval = 3
        /// Never two sounds closer than this.
        var quiet: TimeInterval = 60

        init() {}

        init(arguments: NSDictionary?) {
            func number(_ key: String, _ usual: Double) -> Double { (arguments?[key] as? NSNumber)?.doubleValue ?? usual }
            isOn = arguments?["on"] as? Bool ?? isOn
            red = number("redOver", red)
            sounds = arguments?["beep"] as? Bool ?? sounds
            sound = number("beepOver", sound)
            holds = number("beepAfter", holds)
            quiet = number("beepEvery", quiet)
        }
    }

    /// The limit has just dropped: time to slow down first.
    static let grace: TimeInterval = 8

    var settings: Settings
    private(set) var isOver = false
    private var limit: CarSpeedSign.Limit?
    private var limitSince = Date.distantPast
    private var fastSince: Date?
    private var warned = false
    private var soundAt = Date.distantPast

    init(settings: Settings = Settings()) { self.settings = settings }

    /// True when the sound should play. `speed` in metres a second, negative
    /// when not known. While the directions are `talking` it waits for them.
    mutating func update(speed: Double, limit: CarSpeedSign.Limit?, talking: Bool = false, at now: Date) -> Bool {
        if limit != self.limit {
            // Not the first one of a trip, which the driver is already in.
            if let old = self.limit, let new = limit, new.value < old.value { limitSince = now }
            self.limit = limit
        }
        guard settings.isOn, let limit = limit, speed >= 0 else {
            isOver = false
            fastSince = nil
            return false
        }
        let over = speed * 3.6 - Double(limit.value) * (limit.metric ? 1 : 1.609344)
        isOver = over > (isOver ? 0 : settings.red)
        if over <= 0 { warned = false }
        guard settings.sounds, over >= settings.sound else {
            fastSince = nil
            return false
        }
        let since = fastSince ?? now
        fastSince = since
        guard !warned, !talking, now.timeIntervalSince(since) >= settings.holds, now.timeIntervalSince(limitSince) >= Self.grace,
              now.timeIntervalSince(soundAt) >= settings.quiet else { return false }
        warned = true
        soundAt = now
        return true
    }
}

/// Three high beeps. Music is turned down for them, not paused, the same way
/// as for the spoken directions.
@available(iOS 14.0, *)
final class CarSpeedSound: NSObject, AVAudioPlayerDelegate {
    private var player: AVAudioPlayer?
    private weak var voice: RouteVoiceController?
    var isPlaying: Bool { player != nil }

    /// Says nothing while the directions are being spoken.
    func play(beside voice: RouteVoiceController?) {
        guard voice?.speechSynthesizer.isSpeaking != true, player == nil else { return }
        self.voice = voice
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .voicePrompt, options: [.interruptSpokenAudioAndMixWithOthers, .duckOthers])
            try session.setActive(true)
            let player = try AVAudioPlayer(data: Self.notes)
            player.delegate = self
            player.volume = 1
            guard player.play() else {
                try? session.setActive(false, options: .notifyOthersOnDeactivation)
                return
            }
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
        // Silent at first, while the music goes down.
        for (pitch, seconds) in [(0.0, 0.4), (2200.0, 0.16), (0.0, 0.09), (2200.0, 0.16), (0.0, 0.09), (2200.0, 0.3), (0.0, 0.1)] {
            let count = Int(rate * seconds)
            for i in 0..<count {
                let at = Double(i) / rate
                // Eased in and out, or each note clicks.
                let ease = min(1, at / 0.005, (seconds - at) / 0.02)
                samples.append(Int16(sin(2 * .pi * pitch * at) * max(0, ease) * 0.95 * Double(Int16.max)))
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
