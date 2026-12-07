import { useCallback, useEffect, useRef, useState } from 'react';
import {
  ActivityIndicator,
  PermissionsAndroid,
  Platform,
  Pressable,
  ScrollView,
  StatusBar,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import { StatusBar as ExpoStatusBar } from 'expo-status-bar';
import { useEvent } from 'expo';

import WhisperStream, { MemoryInfo, ModelId, Mode } from './modules/whisper-stream';

const MODELS: { id: ModelId; label: string; size: string }[] = [
  { id: 'tiny.en', label: 'Tiny (fast)', size: '32 MB' },
  { id: 'base.en', label: 'Base (accurate)', size: '60 MB' },
];
const CHART_POINTS = 90; // last 90 s

type ModelState = 'checking' | 'missing' | 'downloading' | 'ready' | 'loading' | 'loaded';

export default function App() {
  const [model, setModel] = useState<ModelId>('tiny.en');
  const [mode, setMode] = useState<Mode>('optimized');
  const [modelState, setModelState] = useState<ModelState>('checking');
  const [progress, setProgress] = useState(0);
  const [loadMs, setLoadMs] = useState<number | null>(null);
  const [recording, setRecording] = useState(false);
  const [elapsed, setElapsed] = useState(0);
  const [transcript, setTranscript] = useState('');
  const [lastChunk, setLastChunk] = useState<string | null>(null);
  const [status, setStatus] = useState('Idle');
  const [error, setError] = useState<string | null>(null);
  const [mem, setMem] = useState<MemoryInfo | null>(null);
  const [history, setHistory] = useState<number[]>([]);
  const [peak, setPeak] = useState(0);
  const [warnings, setWarnings] = useState(0);

  // NAIVE MODE ONLY: keeping raw audio in JS is one of the bugs being reproduced.
  const naiveAudioLog = useRef<string[]>([]);

  const sys = useRef(WhisperStream.getSystemInfo()).current;

  // ---- native events ----------------------------------------------------------------
  const transcriptEvent = useEvent(WhisperStream, 'onTranscript');
  const statusEvent = useEvent(WhisperStream, 'onStatus');
  const errorEvent = useEvent(WhisperStream, 'onError');
  const downloadEvent = useEvent(WhisperStream, 'onDownloadProgress');
  const warningEvent = useEvent(WhisperStream, 'onMemoryWarning');

  useEffect(() => {
    if (!transcriptEvent) return;
    const { text, replace, audioSec, inferenceMs } = transcriptEvent;
    setTranscript((t) => (replace ? text : t ? `${t} ${text}` : text));
    setLastChunk(`${audioSec.toFixed(1)} s of audio → ${(inferenceMs / 1000).toFixed(2)} s to transcribe`);
  }, [transcriptEvent]);

  useEffect(() => {
    if (!statusEvent) return;
    const s = statusEvent.status;
    if (s === 'listening') setStatus('Listening…');
    else if (s === 'stopped') { setStatus('Stopped'); setRecording(false); }
    else if (s === 'stoppedInBackground') { setStatus('Stopped (app went to background)'); setRecording(false); }
    else if (s === 'dropping') setStatus(`Phone too slow: skipped ${statusEvent.droppedSec?.toFixed(0)} s of audio (memory kept flat)`);
    else if (s === 'leak') setStatus(`Leaked whisper contexts: ${statusEvent.leakedContexts}`);
    else if (s === 'modelReleased') { setStatus('Model memory released (app idle in background)'); setModelState('ready'); }
  }, [statusEvent]);

  useEffect(() => { if (errorEvent) setError(errorEvent.message); }, [errorEvent]);
  useEffect(() => { if (warningEvent) setWarnings((w) => w + 1); }, [warningEvent]);
  useEffect(() => {
    if (downloadEvent && downloadEvent.total > 0) setProgress(downloadEvent.received / downloadEvent.total);
  }, [downloadEvent]);

  useEffect(() => {
    const sub = WhisperStream.addListener('onAudioData', (e) => {
      naiveAudioLog.current.push(e.pcm); // BUG (naive mode): grows forever
    });
    return () => sub.remove();
  }, []);

  // ---- model state ------------------------------------------------------------------
  useEffect(() => {
    let alive = true;
    setModelState('checking');
    setLoadMs(null);
    WhisperStream.isModelDownloaded(model).then((ok) => alive && setModelState(ok ? 'ready' : 'missing'));
    return () => { alive = false; };
  }, [model]);

  const download = useCallback(async () => {
    setError(null);
    setProgress(0);
    setModelState('downloading');
    try {
      await WhisperStream.downloadModel(model);
      setModelState('ready');
    } catch (e: any) {
      setError(e?.message ?? String(e));
      setModelState('missing');
    }
  }, [model]);

  const load = useCallback(async () => {
    setError(null);
    setModelState('loading');
    try {
      setLoadMs(await WhisperStream.loadModel(model));
      setModelState('loaded');
    } catch (e: any) {
      setError(e?.message ?? String(e));
      setModelState('ready');
    }
  }, [model]);

  // ---- memory polling (1 s) -----------------------------------------------------------
  useEffect(() => {
    const id = setInterval(async () => {
      try {
        const m = await WhisperStream.getMemoryInfo();
        setMem(m);
        setPeak((p) => Math.max(p, m.pssMB));
        setHistory((h) => [...h.slice(-(CHART_POINTS - 1)), m.pssMB]);
      } catch {}
    }, 1000);
    return () => clearInterval(id);
  }, []);

  // ---- record -------------------------------------------------------------------------
  useEffect(() => {
    if (!recording) return;
    const t0 = Date.now();
    const id = setInterval(() => setElapsed(Math.floor((Date.now() - t0) / 1000)), 500);
    return () => clearInterval(id);
  }, [recording]);

  const toggleRecording = useCallback(async () => {
    setError(null);
    if (recording) {
      setStatus('Finishing…');
      await WhisperStream.stop();
      setRecording(false);
      naiveAudioLog.current = [];
      return;
    }
    if (Platform.OS === 'android') {
      const res = await PermissionsAndroid.request(PermissionsAndroid.PERMISSIONS.RECORD_AUDIO);
      if (res !== PermissionsAndroid.RESULTS.GRANTED) {
        setError('Microphone permission is needed to transcribe.');
        return;
      }
    }
    setTranscript('');
    setLastChunk(null);
    setElapsed(0);
    setPeak(0);
    try {
      await WhisperStream.start(model, mode);
      if (mode === 'optimized') setModelState('loaded');
      setRecording(true);
    } catch (e: any) {
      setError(e?.message ?? String(e));
    }
  }, [recording, model, mode]);

  const canRecord = modelState === 'ready' || modelState === 'loaded';
  const naive = mode === 'naive';
  const accent = naive ? '#D64545' : '#1F8A5B';
  const chartMax = Math.max(400, ...history) * 1.1;

  return (
    <View style={styles.root}>
      <ExpoStatusBar style="dark" />
      <ScrollView contentContainerStyle={styles.scroll}>
        <Text style={styles.title}>On-Device Speech</Text>
        <Text style={styles.subtitle}>Whisper running fully offline on this phone</Text>

        {/* Model */}
        <View style={styles.card}>
          <Text style={styles.cardTitle}>1 · Model</Text>
          <Segmented
            options={MODELS.map((m) => ({ value: m.id, label: `${m.label}\n${m.size}` }))}
            value={model}
            onChange={(v) => !recording && setModel(v as ModelId)}
            accent="#2D5BD8"
          />
          <View style={styles.row}>
            {modelState === 'checking' && <ActivityIndicator />}
            {modelState === 'missing' && <Button label="Download model" onPress={download} color="#2D5BD8" />}
            {modelState === 'downloading' && (
              <View style={{ flex: 1 }}>
                <Text style={styles.muted}>Downloading… {Math.round(progress * 100)}%</Text>
                <View style={styles.progressTrack}>
                  <View style={[styles.progressFill, { width: `${progress * 100}%` }]} />
                </View>
              </View>
            )}
            {modelState === 'ready' && <Button label="Load model" onPress={load} color="#2D5BD8" />}
            {modelState === 'loading' && <Text style={styles.muted}>Loading model…</Text>}
            {modelState === 'loaded' && (
              <Text style={styles.ok}>✓ Loaded once and kept{loadMs != null ? ` (${loadMs} ms)` : ''}</Text>
            )}
          </View>
        </View>

        {/* Mode */}
        <View style={styles.card}>
          <Text style={styles.cardTitle}>2 · Pipeline</Text>
          <Segmented
            options={[
              { value: 'optimized', label: 'Optimized\n(the fix)' },
              { value: 'naive', label: 'Naive\n(reproduces OOM)' },
            ]}
            value={mode}
            onChange={(v) => !recording && setMode(v as Mode)}
            accent={accent}
          />
          <Text style={styles.muted}>
            {naive
              ? 'Common mistakes: whole recording kept in memory, audio sent to JS, a new model copy for every pass. Memory climbs until Android kills the app.'
              : 'Fixed buffers, one shared model, audio stays native, cut at speech pauses. Memory stays flat for as long as you record.'}
          </Text>
        </View>

        {/* Record */}
        <Pressable
          onPress={toggleRecording}
          disabled={!canRecord}
          style={({ pressed }) => [
            styles.recordBtn,
            { backgroundColor: recording ? '#222' : accent, opacity: !canRecord ? 0.4 : pressed ? 0.85 : 1 },
          ]}>
          <Text style={styles.recordText}>{recording ? `■  Stop   ${fmt(elapsed)}` : '●  Start recording'}</Text>
        </Pressable>
        <Text style={[styles.muted, { textAlign: 'center' }]}>{status}</Text>
        {error && <Text style={styles.error}>{error}</Text>}

        {/* Memory */}
        <View style={styles.card}>
          <View style={styles.rowBetween}>
            <Text style={styles.cardTitle}>Memory (live)</Text>
            {mem?.lowMemory && <Text style={styles.badge}>DEVICE LOW ON MEMORY</Text>}
          </View>
          <View style={styles.rowBetween}>
            <View>
              <Text style={[styles.big, { color: accent }]}>{mem ? mem.pssMB.toFixed(0) : '–'} MB</Text>
              <Text style={styles.muted}>app total (PSS) · peak {peak.toFixed(0)} MB</Text>
            </View>
            <View style={{ alignItems: 'flex-end' }}>
              <Text style={styles.stat}>Native {mem?.nativeHeapMB.toFixed(0) ?? '–'} MB</Text>
              <Text style={styles.stat}>Java {mem?.javaHeapMB.toFixed(0) ?? '–'} / {mem?.javaHeapMaxMB.toFixed(0) ?? '–'} MB</Text>
              <Text style={styles.stat}>Phone free {mem?.deviceAvailMB.toFixed(0) ?? '–'} MB</Text>
            </View>
          </View>
          <View style={styles.chart}>
            {history.map((v, i) => (
              <View key={i} style={[styles.bar, { height: `${(v / chartMax) * 100}%`, backgroundColor: accent }]} />
            ))}
          </View>
          <Text style={styles.mutedSmall}>
            Last {CHART_POINTS} s · scale 0–{chartMax.toFixed(0)} MB · memory warnings from Android: {warnings}
          </Text>
        </View>

        {/* Transcript */}
        <View style={styles.card}>
          <Text style={styles.cardTitle}>Transcript</Text>
          <Text style={styles.transcript}>{transcript || (recording ? 'Speak — text appears after each pause…' : '—')}</Text>
          {lastChunk && <Text style={styles.mutedSmall}>{lastChunk}</Text>}
        </View>

        <Text style={styles.footer}>
          {sys.cores} CPU cores · {sys.inferenceThreads} inference threads · whisper.cpp v1.9.6 · audio never leaves the phone
        </Text>
      </ScrollView>
    </View>
  );
}

function Segmented(props: {
  options: { value: string; label: string }[];
  value: string;
  onChange: (v: string) => void;
  accent: string;
}) {
  return (
    <View style={styles.segment}>
      {props.options.map((o) => {
        const active = o.value === props.value;
        return (
          <Pressable
            key={o.value}
            onPress={() => props.onChange(o.value)}
            style={[styles.segmentItem, active && { backgroundColor: props.accent }]}>
            <Text style={[styles.segmentText, active && { color: '#fff' }]}>{o.label}</Text>
          </Pressable>
        );
      })}
    </View>
  );
}

function Button({ label, onPress, color }: { label: string; onPress: () => void; color: string }) {
  return (
    <Pressable onPress={onPress} style={({ pressed }) => [styles.btn, { backgroundColor: color, opacity: pressed ? 0.85 : 1 }]}>
      <Text style={styles.btnText}>{label}</Text>
    </Pressable>
  );
}

const fmt = (s: number) => `${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`;

const styles = StyleSheet.create({
  root: { flex: 1, backgroundColor: '#F4F5F7' },
  scroll: { padding: 16, paddingTop: (StatusBar.currentHeight ?? 24) + 16, paddingBottom: 48, gap: 12 },
  title: { fontSize: 26, fontWeight: '700', color: '#111' },
  subtitle: { fontSize: 14, color: '#666', marginTop: -8 },
  card: { backgroundColor: '#fff', borderRadius: 14, padding: 14, gap: 10, elevation: 1 },
  cardTitle: { fontSize: 13, fontWeight: '700', color: '#333', letterSpacing: 0.3 },
  row: { flexDirection: 'row', alignItems: 'center', minHeight: 40 },
  rowBetween: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center' },
  segment: { flexDirection: 'row', backgroundColor: '#EEF0F3', borderRadius: 10, padding: 3 },
  segmentItem: { flex: 1, paddingVertical: 8, borderRadius: 8, alignItems: 'center' },
  segmentText: { fontSize: 13, fontWeight: '600', color: '#444', textAlign: 'center' },
  btn: { paddingHorizontal: 18, paddingVertical: 10, borderRadius: 10 },
  btnText: { color: '#fff', fontWeight: '700' },
  progressTrack: { height: 6, backgroundColor: '#E3E6EB', borderRadius: 3, marginTop: 6, overflow: 'hidden' },
  progressFill: { height: 6, backgroundColor: '#2D5BD8' },
  recordBtn: { borderRadius: 16, paddingVertical: 18, alignItems: 'center' },
  recordText: { color: '#fff', fontSize: 18, fontWeight: '700' },
  big: { fontSize: 34, fontWeight: '800' },
  stat: { fontSize: 13, color: '#444' },
  chart: { height: 90, flexDirection: 'row', alignItems: 'flex-end', gap: 1, backgroundColor: '#FAFBFC', borderRadius: 8, padding: 4 },
  bar: { flex: 1, borderTopLeftRadius: 1, borderTopRightRadius: 1, minHeight: 1 },
  transcript: { fontSize: 16, lineHeight: 23, color: '#111' },
  muted: { fontSize: 13, color: '#666', lineHeight: 18 },
  mutedSmall: { fontSize: 11, color: '#888' },
  ok: { color: '#1F8A5B', fontWeight: '600' },
  error: { color: '#B00020', textAlign: 'center', fontSize: 13 },
  badge: { fontSize: 10, fontWeight: '800', color: '#fff', backgroundColor: '#D64545', paddingHorizontal: 6, paddingVertical: 2, borderRadius: 4 },
  footer: { fontSize: 11, color: '#999', textAlign: 'center', marginTop: 4 },
});
