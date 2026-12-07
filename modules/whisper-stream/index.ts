import { NativeModule, requireNativeModule } from 'expo';

export type ModelId = 'tiny.en' | 'base.en';
export type Mode = 'optimized' | 'naive';

export type MemoryInfo = {
  pssMB: number;          // total memory the app really uses (what Android kills on)
  javaHeapMB: number;
  javaHeapMaxMB: number;
  nativeHeapMB: number;   // whisper model + buffers live here
  deviceAvailMB: number;
  deviceTotalMB: number;
  lowMemory: boolean;
  modelLoaded: boolean;
};

export type WhisperStreamEvents = {
  onTranscript: (e: { text: string; replace: boolean; audioSec: number; inferenceMs: number }) => void;
  onStatus: (e: { status: string; droppedSec?: number; leakedContexts?: number }) => void;
  onAudioData: (e: { pcm: string }) => void;
  onDownloadProgress: (e: { model: string; received: number; total: number }) => void;
  onMemoryWarning: (e: { level: number }) => void;
  onError: (e: { message: string }) => void;
};

declare class WhisperStreamModule extends NativeModule<WhisperStreamEvents> {
  isModelDownloaded(model: ModelId): Promise<boolean>;
  downloadModel(model: ModelId): Promise<string>;
  /** Resolves with load time in ms. */
  loadModel(model: ModelId): Promise<number>;
  unloadModel(): Promise<void>;
  start(model: ModelId, mode: Mode): Promise<void>;
  stop(): Promise<void>;
  getMemoryInfo(): Promise<MemoryInfo>;
  getSystemInfo(): { whisper: string; cores: number; inferenceThreads: number };
}

export default requireNativeModule<WhisperStreamModule>('WhisperStream');
