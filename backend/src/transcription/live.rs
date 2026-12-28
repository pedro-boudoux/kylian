//! Transcribes a dictation while the user is still speaking.
//!
//! Every pause in the speech, or every few seconds without one, starts a pass of the engine. If the
//! user is done, the text is ready, or nearly ready, by the time the upload ends.
//!
//! A pass covers what is new and a few seconds before it, so the work left at the end stays small
//! however long the user talks. Its text is joined to the earlier text at a point where both have
//! the same words at the same time. Words near the edge of a pass are unreliable, and so is the full
//! stop an engine puts after whatever it heard last. Joining before the edge drops both. Without
//! such a point, the pass is repeated with more context, which covers a short dictation as a whole.

use std::{
    future::Future,
    ops::{Range, RangeInclusive},
    pin::Pin,
    sync::Arc,
    time::Duration,
};

use async_trait::async_trait;
use tokio::{
    sync::{mpsc, watch},
    task::JoinHandle,
    time::{timeout, Instant},
};

use crate::errors::TranscriptionError;

const SAMPLE_RATE: usize = 16_000;

/// Speech is measured in slices of 20 ms.
const SLICE: usize = SAMPLE_RATE / 50;
const PAUSE_SLICES: usize = 8;
/// Quiet audio kept around the speech. Single words are recognised best with little of it.
const MARGIN_SLICES: usize = 7;
/// A single word is often misheard. If the engine is less sure than this of a dictation of up to 1.2
/// seconds, it listens again with hardly any quiet audio, and the text it is surer of counts. It only
/// does so before the user is done, when there is nothing else to do: the gain is not worth a wait.
const SURE: f32 = 0.8;
const MAX_LONE_SLICES: usize = 60;
const TIGHT_MARGIN_SLICES: usize = 1;
/// Loudness is judged against the last 30 seconds.
const LEVEL_HISTORY_SLICES: usize = 30 * 50;
/// With less contrast than this, speech and background cannot be told apart.
const MIN_CONTRAST_DB: f32 = 12.0;

/// Speech without a pause is transcribed this often.
const MAX_WAIT_SLICES: usize = 4 * 50;
/// In between, a glimpse at the latest words keeps the preview up to date. The first one comes sooner,
/// because the first words show the user that Kylian hears them.
const GLIMPSE_SLICES: usize = 2 * 50;
const FIRST_GLIMPSE_SLICES: usize = 25;
/// Loading an engine for a glimpse starts this long before.
const LOADING_SLICES: usize = 50;
/// Speech that stopped this long ago may be a pause, which calls for a real pass instead.
const TALKING_SLICES: usize = 3;
/// No pass has more new speech than 20 seconds, because the time for a pass grows faster than its
/// length. On a phone, 10 seconds took 2 seconds, and 165 seconds took 92.
const MAX_PASS_SLICES: usize = 20 * 50;
/// If nothing stands out as speech, everything counts as speech, in parts of this length.
const NOISY_SLICES: usize = 10 * 50;
/// How far a pass reaches back into earlier text at first, in hundredths of a second.
const OVERLAP_CS: usize = 150;
/// The start of a pass moves back by up to this much more to fall into a gap between words.
const GAP_SEARCH_CS: usize = 200;
/// Texts are joined about this long before the end of the earlier one.
const EDGE_CS: usize = 120;
/// How much the time of the same word may differ between passes.
const TIME_TOLERANCE_CS: usize = 30;
/// After silence this long, a pass starts afresh instead of listening to it again.
const LONG_SILENCE_CS: usize = 300;
/// How often a pass is repeated with four times the overlap if its text does not fit.
const MAX_RETRIES: u32 = 2;
/// Sound that gave no words is listened to again for this long, in case the engine missed some.
const MAX_REPEAT_CS: usize = 2_000;

/// The engine can skip an opening phrase. This much sound before the first word is listened to again.
/// From a shorter one, the engine would make up words.
const OPENING_SLICES: usize = 20;
/// Sound counts only if it is at most this much quieter than the words.
const OPENING_DB: f32 = 10.0;

/// A client sends audio all the time while it records. After a gap like this it is gone, and must not
/// keep the engine from the next dictation.
const MAX_SILENT_CONNECTION: Duration = Duration::from_secs(10);

/// One piece of recognised text, with its time in hundredths of a second. A word starts with a space.
#[derive(Clone, Debug, PartialEq)]
pub struct Token {
    pub text: String,
    pub start_cs: usize,
    pub end_cs: usize,
    /// How probable the engine thinks it is, from 0 to 1.
    pub probability: f32,
}

/// Turns 16 kHz mono samples into text.
#[async_trait]
pub trait SpeechDecoder: Send + Sync {
    /// Gets ready in the background for `count` calls to `decode` at the same time. Calls that are
    /// being worked on are among them.
    fn warm_up(&self, count: usize);
    /// Dropping the future stops the work.
    async fn decode(&self, samples: Vec<i16>) -> Result<Vec<Token>, TranscriptionError>;
}

/// A dictation in progress. Dropping it stops all work on it.
pub struct LiveTranscription {
    audio: Option<mpsc::UnboundedSender<Vec<i16>>>,
    previews: watch::Receiver<String>,
    task: JoinHandle<Result<String, TranscriptionError>>,
}

impl LiveTranscription {
    /// `polish` formats partial previews and the final text before they are returned.
    pub fn start(
        decoder: Arc<dyn SpeechDecoder>,
        polish: impl Fn(String) -> String + Send + Sync + 'static,
    ) -> Self {
        // Bounded by the upload limit, which is enforced before samples get here.
        let (sender, receiver) = mpsc::unbounded_channel();
        let (preview_tx, preview_rx) = watch::channel(String::new());
        Self {
            audio: Some(sender),
            previews: preview_rx,
            task: tokio::spawn(async move {
                // `LiveTranscription` itself holds one receiver.
                let is_watched = || preview_tx.receiver_count() > 1;
                let text = transcribe(decoder, receiver, is_watched, |partial| {
                    let polished = polish(partial);
                    if !polished.is_empty() {
                        preview_tx.send_if_modified(|current| {
                            if *current == polished {
                                false
                            } else {
                                *current = polished;
                                true
                            }
                        });
                    }
                })
                .await?;
                Ok(polish(text))
            }),
        }
    }

    /// Watches partial transcripts as passes finish while the user is still speaking.
    pub fn previews(&self) -> watch::Receiver<String> {
        self.previews.clone()
    }

    pub fn push(&self, samples: Vec<i16>) {
        if let Some(audio) = &self.audio {
            // Fails only if the task already ended with an error, which `finish` reports.
            let _ = audio.send(samples);
        }
    }

    /// Call once all audio has arrived, so that the last pass can start.
    pub fn end_audio(&mut self) {
        self.audio = None;
    }

    pub async fn finish(mut self) -> Result<String, TranscriptionError> {
        self.end_audio();
        (&mut self.task)
            .await
            .map_err(|_| TranscriptionError::Failed)?
    }
}

impl Drop for LiveTranscription {
    fn drop(&mut self) {
        self.task.abort();
    }
}

type Decoding = Pin<Box<dyn Future<Output = Result<Vec<Token>, TranscriptionError>> + Send>>;

struct Running {
    pass: Pass,
    started: Instant,
    decoding: Decoding,
}

impl Running {
    /// Whether the last pass would be done sooner if it covered this speech as well, instead of
    /// waiting for this pass. `pace` is the time taken per unit of work.
    fn is_quicker_to_repeat(&self, dictation: &Dictation, pace: f64) -> bool {
        let remaining = self.pass.work() * pace - self.started.elapsed().as_secs_f64();
        let repeated = (self.pass.heard - dictation.heard) as f64 / SAMPLE_RATE as f64;
        remaining > repeated * pace
    }
}

async fn transcribe(
    decoder: Arc<dyn SpeechDecoder>,
    mut audio: mpsc::UnboundedReceiver<Vec<i16>>,
    is_watched: impl Fn() -> bool,
    mut on_partial: impl FnMut(String),
) -> Result<String, TranscriptionError> {
    let start = |dictation: &Dictation, pass: Pass| {
        let decoder = decoder.clone();
        let samples = dictation.samples[pass.audio.clone()].to_vec();
        Running {
            pass,
            started: Instant::now(),
            decoding: Box::pin(async move { decoder.decode(samples).await }),
        }
    };

    decoder.warm_up(1);
    let mut dictation = Dictation::default();
    let mut running: Option<Running> = None;
    // Time taken per unit of work, to judge at the end what is quicker.
    let mut pace = 0.2;
    loop {
        tokio::select! {
            samples = timeout(MAX_SILENT_CONNECTION, audio.recv()) => match samples {
                Ok(Some(samples)) => dictation.push(&samples),
                Ok(None) => break,
                Err(_) => return Err(TranscriptionError::Failed),
            },
            tokens = async { running.as_mut().expect("guarded by the condition").decoding.as_mut().await },
                if running.is_some() =>
            {
                if let Some(done) = running.take() {
                    pace = done.started.elapsed().as_secs_f64() / done.pass.work();
                    let tokens = done.pass.usable(tokens)?;
                    if done.pass.is_glimpse() {
                        on_partial(dictation.text_with_glimpse(&done.pass, tokens));
                    } else {
                        dictation.accept(&done.pass, tokens);
                        on_partial(dictation.text());
                    }
                }
            }
        }
        // A glimpse makes way for every pass.
        if running
            .as_ref()
            .is_none_or(|running| running.pass.is_glimpse())
        {
            // No second opinion starts once the user is done.
            let wanted = |pass: &Pass| pass.purpose != Purpose::SecondOpinion || !audio.is_closed();
            let mut next = dictation.next_pass().filter(wanted);
            if next.is_none() && running.is_none() && is_watched() {
                next = dictation.next_glimpse();
            }
            if let Some(pass) = next {
                running = Some(start(&dictation, pass));
            }
        }
        // Another pass will follow only if the user goes on. Until then, leave the CPU to this one.
        let pass = running
            .as_ref()
            .filter(|running| !running.pass.is_glimpse());
        let covered = pass.map_or(dictation.heard, |running| running.pass.heard);
        if let Some(due) = dictation.glimpse_due(covered) {
            // A pass can take the place of a glimpse at any time, and the last one that of another
            // pass. Neither must have to wait for the model.
            let glimpse_soon = is_watched() && due <= dictation.levels.len() + LOADING_SLICES;
            let replaceable =
                pass.is_some_and(|running| running.is_quicker_to_repeat(&dictation, pace));
            decoder.warm_up(if glimpse_soon || replaceable { 2 } else { 1 });
        }
    }

    // Everything has arrived. Let a pass finish if it covers all speech, or if it is so far along
    // that waiting for it is quicker than covering the same speech again. No other pass covers a
    // skipped opening. A second opinion is not worth a wait.
    if let Some(latest) = &running {
        let unwanted = match latest.pass.purpose {
            Purpose::NewSpeech { .. } => {
                dictation.speech_after(latest.pass.heard)
                    && latest.is_quicker_to_repeat(&dictation, pace)
            }
            Purpose::Opening => false,
            Purpose::SecondOpinion | Purpose::Glimpse => true,
        };
        if unwanted {
            running = None;
        }
    }
    loop {
        let next = match running.take() {
            Some(running) => running,
            None => match dictation.last_pass() {
                Some(pass) => start(&dictation, pass),
                None => break,
            },
        };
        let tokens = next.pass.usable(next.decoding.await)?;
        dictation.accept(&next.pass, tokens);
        on_partial(dictation.text());
    }
    let text = dictation.text();
    if text.is_empty() {
        Err(TranscriptionError::NoSpeechDetected)
    } else {
        Ok(text)
    }
}

/// One run of the engine over part of the dictation.
#[derive(Clone, Debug, PartialEq)]
struct Pass {
    /// The samples given to the engine.
    audio: Range<usize>,
    /// The sample up to which everything said is covered afterwards.
    heard: usize,
    purpose: Purpose,
}

#[derive(Clone, Debug, PartialEq)]
enum Purpose {
    /// If this is all the user said and short enough for a single word, `tight` is a closer cut of it.
    NewSpeech { tight: Option<Range<usize>> },
    /// Covers the sound before the first word, where the engine seems to have skipped a phrase.
    Opening,
    /// Listens again to a single word.
    SecondOpinion,
    /// Only shows the latest words early. The text does not come from here.
    Glimpse,
}

impl Pass {
    fn is_glimpse(&self) -> bool {
        self.purpose == Purpose::Glimpse
    }

    /// Seconds of audio, and about as much on top as every pass costs regardless of its length.
    fn work(&self) -> f64 {
        self.audio.len() as f64 / SAMPLE_RATE as f64 + 0.5
    }

    /// Counts the times of its tokens from the start of the dictation, and returns by how much they moved.
    fn in_dictation(&self, mut tokens: Vec<Token>) -> (usize, Vec<Token>) {
        let offset = self.audio.start * 100 / SAMPLE_RATE;
        for token in &mut tokens {
            token.start_cs += offset;
            token.end_cs += offset;
        }
        (offset, tokens)
    }

    /// The result of the pass. One that only improves the text must not cost the user that text.
    fn usable(
        &self,
        tokens: Result<Vec<Token>, TranscriptionError>,
    ) -> Result<Vec<Token>, TranscriptionError> {
        match self.purpose {
            Purpose::NewSpeech { .. } => tokens,
            Purpose::Opening | Purpose::SecondOpinion | Purpose::Glimpse => {
                Ok(tokens.unwrap_or_default())
            }
        }
    }
}

#[derive(Default)]
struct Dictation {
    samples: Vec<i16>,
    /// Loudness of each complete slice, in decibels below full scale.
    levels: Vec<f32>,
    /// The latest loudness that separated speech from background.
    threshold: Option<f32>,
    /// The text so far, with times counted from the start of the dictation.
    tokens: Vec<Token>,
    /// The sample up to which `tokens` accounts for everything.
    heard: usize,
    /// A pass that may improve the first words.
    extra: Option<Pass>,
    /// How often the latest passes could not be joined. Each time quadruples the overlap.
    retries: u32,
    /// The slice at which the latest glimpse started, or zero as long as none has found a word.
    glimpsed: usize,
}

impl Dictation {
    fn push(&mut self, samples: &[i16]) {
        self.samples.extend_from_slice(samples);
        while let Some(slice) = self
            .samples
            .get(self.levels.len() * SLICE..(self.levels.len() + 1) * SLICE)
        {
            self.levels.push(level(slice));
        }
        // Half a minute of silence has no contrast either, but the earlier speech told the level.
        self.threshold = self.current_threshold().or(self.threshold);
        // If the user goes on, it was no single word.
        let second_opinion = |extra: &Pass| extra.purpose == Purpose::SecondOpinion;
        if self.extra.as_ref().is_some_and(second_opinion)
            && self.unheard_speech(self.heard).is_some()
        {
            self.extra = None;
        }
    }

    fn threshold(&self) -> Option<f32> {
        self.threshold
    }

    /// The loudness that separates speech from background, if there is enough contrast to tell.
    fn current_threshold(&self) -> Option<f32> {
        let mut recent =
            self.levels[self.levels.len().saturating_sub(LEVEL_HISTORY_SLICES)..].to_vec();
        if recent.is_empty() {
            return None;
        }
        recent.sort_by(f32::total_cmp);
        let background = recent[recent.len() / 10];
        let speech = recent[recent.len() * 98 / 100];
        (speech - background >= MIN_CONTRAST_DB).then(|| (background + 5.0).max(speech - 50.0))
    }

    /// First and last slice of speech at or after a sample. A click or a tap is too short to count.
    fn speech_from(&self, sample: usize, threshold: f32) -> Option<(usize, usize)> {
        const WINDOW: usize = 8;
        const LOUD: usize = 4;
        let first_slice = sample.div_ceil(SLICE);
        let levels = self.levels.get(first_slice..)?;
        let mut found: Option<(usize, usize)> = None;
        let mut loud = 0;
        for (index, level) in levels.iter().enumerate() {
            loud += usize::from(*level > threshold);
            if index >= WINDOW {
                loud -= usize::from(levels[index - WINDOW] > threshold);
            }
            if loud >= LOUD && *level > threshold {
                let (first, _) = found.unwrap_or_else(|| {
                    let window = (index + 1).saturating_sub(WINDOW)..=index;
                    let start = window.clone().find(|&i| levels[i] > threshold);
                    (first_slice + start.unwrap_or(index), 0)
                });
                found = Some((first, first_slice + index));
            }
        }
        found
    }

    /// Whether anything was said after a sample. Without enough contrast to tell, assume so.
    fn speech_after(&self, sample: usize) -> bool {
        match self.threshold() {
            Some(threshold) => self.speech_from(sample, threshold).is_some(),
            None => self.samples.len() > sample,
        }
    }

    /// First and last slice of what the next pass should cover.
    fn unheard_part(&self) -> Option<(usize, usize)> {
        if self.threshold().is_some() {
            return self.unheard_speech(self.heard);
        }
        let first = self.heard / SLICE;
        (self.levels.len() >= first + NOISY_SLICES).then(|| (first, self.levels.len() - 1))
    }

    /// First and last slice of speech after a sample, if it clearly is speech.
    fn unheard_speech(&self, sample: usize) -> Option<(usize, usize)> {
        self.speech_from(sample, self.threshold()?)
    }

    /// The pass to start now, if the user paused or has been talking for a while.
    fn next_pass(&self) -> Option<Pass> {
        if self.extra.is_some() {
            return self.extra.clone();
        }
        let (first, last) = self.unheard_part()?;
        let paused = self.levels.len() - 1 - last >= PAUSE_SLICES;
        let overdue = self.levels.len() - first >= MAX_WAIT_SLICES;
        (paused || overdue).then(|| self.pass(first, last))
    }

    /// A look at the words since the last pass, if the user goes on talking and it is time for one.
    fn next_glimpse(&mut self) -> Option<Pass> {
        let now = self.levels.len();
        if now < self.glimpse_due(self.heard)? {
            return None;
        }
        let (first, last) = self.unheard_speech(self.heard)?;
        if now - last > TALKING_SLICES {
            return None;
        }
        self.glimpsed = now;
        Some(Pass {
            purpose: Purpose::Glimpse,
            ..self.pass(first, last)
        })
    }

    /// The slice at which it is time for a glimpse at the speech after a sample, if there is any.
    fn glimpse_due(&self, sample: usize) -> Option<usize> {
        let (first, _) = self.unheard_speech(sample)?;
        let wait = if self.heard == 0 && self.glimpsed == 0 {
            FIRST_GLIMPSE_SLICES
        } else {
            GLIMPSE_SLICES
        };
        Some(first.max(self.glimpsed) + wait)
    }

    /// The pass needed once all audio has arrived, if the text does not cover everything yet.
    fn last_pass(&self) -> Option<Pass> {
        let opening = |extra: &&Pass| extra.purpose == Purpose::Opening;
        if let Some(extra) = self.extra.as_ref().filter(opening) {
            return Some(extra.clone());
        }
        if self.heard > 0 && !self.speech_after(self.heard) {
            return None;
        }
        self.unheard_speech(self.heard)
            .map(|(first, last)| self.pass(first, last))
            // Better to transcribe background noise than to drop speech that was hard to detect.
            .or_else(|| {
                let first = self.heard / SLICE;
                if self.levels.len() > first + MAX_PASS_SLICES {
                    return Some(self.pass(first, self.levels.len() - 1));
                }
                let start = if self.heard == 0 {
                    0
                } else {
                    self.overlap_start(self.heard)
                };
                (self.samples.len() > self.heard).then_some(Pass {
                    audio: start..self.samples.len(),
                    heard: self.samples.len(),
                    purpose: Purpose::NewSpeech { tight: None },
                })
            })
    }

    /// Covers the unheard speech between two slices, and enough earlier speech to join the texts.
    fn pass(&self, first: usize, last: usize) -> Pass {
        let last = if last - first > MAX_PASS_SLICES {
            // Cut where it is quiet, so that no word is cut in half.
            self.quietest_slice(first + MAX_PASS_SLICES * 3 / 4..=first + MAX_PASS_SLICES)
        } else {
            last
        };
        let end = ((last + 1 + MARGIN_SLICES) * SLICE).min(self.samples.len());
        let fresh = first.saturating_sub(MARGIN_SLICES) * SLICE;
        let lone = self.heard == 0 && last - first < MAX_LONE_SLICES;
        let tight = first.saturating_sub(TIGHT_MARGIN_SLICES) * SLICE
            ..((last + 1 + TIGHT_MARGIN_SLICES) * SLICE).min(self.samples.len());
        Pass {
            audio: self.overlap_start(fresh)..end,
            // Not the end of the recording: the next word may have started, too short to notice yet.
            heard: (last + 1) * SLICE,
            purpose: Purpose::NewSpeech {
                tight: lone.then_some(tight),
            },
        }
    }

    /// Where a pass has to start so that its text can be joined to the earlier text.
    fn overlap_start(&self, fresh: usize) -> usize {
        let Some(latest) = self.tokens.last() else {
            // Without any words yet, earlier passes may have missed some.
            let since = if self.heard == 0 { 0 } else { MAX_REPEAT_CS };
            return fresh.saturating_sub(to_sample(since));
        };
        // The engine can stop in the middle of speech, so the time since the last word may not have
        // been silent. The end of a word is not exact, hence the allowance.
        let silent = !self.threshold.is_some_and(|threshold| {
            self.speech_from(to_sample(latest.end_cs + 50), threshold)
                .is_some_and(|(first, _)| first.saturating_sub(MARGIN_SLICES) * SLICE < fresh)
        });
        let since = if silent {
            LONG_SILENCE_CS
        } else {
            MAX_REPEAT_CS
        };
        if fresh >= to_sample(latest.end_cs + since) && self.retries == 0 {
            return fresh;
        }
        let beginning = self.beginning();
        let Some(target) = latest.end_cs.checked_sub(OVERLAP_CS << (2 * self.retries)) else {
            return beginning;
        };
        // The widest gap between words in the search range, so that no word is cut in half. Of a
        // long silence only the part in that range counts.
        let earliest = target.saturating_sub(GAP_SEARCH_CS);
        let gaps = || {
            (1..self.tokens.len())
                .filter(|&index| self.tokens[index].is_word_start())
                .map(|index| self.tokens[index - 1].end_cs..self.tokens[index].start_cs)
        };
        gaps()
            .filter(|gap| gap.start <= target && gap.end >= earliest)
            .map(|gap| gap.start.max(earliest)..gap.end)
            .max_by_key(|gap| gap.len())
            // A drawn-out word can fill the whole range. The pass then starts right before it, because
            // starting over from the beginning can take minutes in a long dictation.
            .or_else(|| gaps().rfind(|gap| gap.end < earliest))
            .map_or(beginning, |gap| self.quietest(gap).max(beginning))
    }

    /// A pass over what came between a sample and the first word, if enough of it was as loud as speech.
    fn skipped_opening(&self, from: usize) -> Option<Pass> {
        // The time of a single word is too inexact to tell what came before it.
        let [first, _, ..] = &words(&self.tokens)[..] else {
            return None;
        };
        let first = to_sample(first.start_cs);
        let from = from.max(self.beginning());
        let before = self.levels.get(from / SLICE..first / SLICE)?;
        let words = self.levels.get(first / SLICE..self.heard / SLICE)?;
        let loudness = words.iter().sum::<f32>() / words.len() as f32;
        let loud = before
            .iter()
            .filter(|&&level| level > loudness - OPENING_DB);
        (loud.count() >= OPENING_SLICES).then_some(Pass {
            audio: from..first,
            heard: self.heard,
            purpose: Purpose::Opening,
        })
    }

    /// Where a pass over the whole dictation starts. Skips a long silence before the first word.
    fn beginning(&self) -> usize {
        self.tokens.first().map_or(0, |first| {
            to_sample(first.start_cs.saturating_sub(LONG_SILENCE_CS)) / SLICE * SLICE
        })
    }

    /// The quietest sample position in a gap between two words.
    fn quietest(&self, gap: Range<usize>) -> usize {
        let from = to_sample(gap.start) / SLICE;
        let to = (to_sample(gap.end) / SLICE).min(self.levels.len() - 1);
        self.quietest_slice(from..=to) * SLICE
    }

    fn quietest_slice(&self, slices: RangeInclusive<usize>) -> usize {
        let first = *slices.start();
        slices
            .min_by(|a, b| self.levels[*a].total_cmp(&self.levels[*b]))
            .unwrap_or(first)
    }

    /// Joins the text of a pass to the earlier text, or arranges for a pass with more context.
    fn accept(&mut self, pass: &Pass, tokens: Vec<Token>) {
        let (offset, mut tokens) = pass.in_dictation(tokens);
        let extra = self.extra.take();
        let tight = match &pass.purpose {
            Purpose::NewSpeech { tight } => tight.clone(),
            Purpose::Opening => {
                let end = words_before(&tokens, &self.tokens);
                self.tokens.splice(..0, tokens.drain(..end));
                return;
            }
            Purpose::SecondOpinion => {
                if extra.is_some() && certainty(&tokens) > certainty(&self.tokens) {
                    self.tokens = tokens;
                }
                return;
            }
            Purpose::Glimpse => return,
        };
        let first_words = self.tokens.is_empty();
        let whole = pass.audio.start <= self.beginning();
        match self.splice(&tokens, offset, whole) {
            Some((keep, skip)) => {
                self.tokens.truncate(keep);
                self.tokens.extend(tokens.drain(skip..));
            }
            None => {
                self.retries += 1;
                return;
            }
        }
        self.retries = 0;
        self.heard = pass.heard;
        if first_words && !self.tokens.is_empty() {
            let doubtful = tight.filter(|_| {
                certainty(&self.tokens) < SURE && self.unheard_speech(self.heard).is_none()
            });
            self.extra = self
                .skipped_opening(pass.audio.start)
                .or(doubtful.map(|audio| Pass {
                    audio,
                    heard: self.heard,
                    purpose: Purpose::SecondOpinion,
                }));
        }
    }

    /// How many tokens of the earlier text to keep, and how many of the later one to skip. `None`
    /// asks for a pass with more context.
    fn splice(&self, later: &[Token], offset: usize, whole: bool) -> Option<(usize, usize)> {
        let all = self.tokens.len();
        let last_try = self.retries >= MAX_RETRIES;
        let Some(latest) = self.tokens.last().map(|token| token.end_cs) else {
            return Some((0, 0));
        };
        if later.is_empty() {
            // The engine sometimes returns nothing for clear speech. That never replaces words.
            let enough = whole || last_try || latest + MAX_REPEAT_CS <= offset;
            return enough.then_some((all, 0));
        }
        if latest <= offset {
            return Some((all, 0));
        }
        let (keep, skip) = if whole {
            // The engine can also skip an opening phrase that an earlier pass heard. One or two words
            // are more likely a noise or half a word that this pass got right.
            let heard = words_before(&self.tokens, later);
            let phrase = words(&self.tokens[..heard]).len() >= 3;
            (if phrase { heard } else { 0 }, 0)
        } else {
            // A pass starts between two words, so it can also be joined there. That is safe after a
            // long silence, and otherwise better than listening to a long dictation all over again.
            let start = self.tokens.partition_point(|token| token.end_cs <= offset);
            let clean = last_try || self.silent_before(start);
            joint(&self.tokens, later).or_else(|| clean.then_some((start, 0)))?
        };
        // The engine can also skip a sentence. Do not let the gap replace words heard before.
        if !skips_words(&self.tokens[keep..], &later[skip..]) {
            Some((keep, skip))
        } else {
            let new = |token: &Token| token.is_word_start() && token.start_cs >= latest;
            // Without the full stop the engine puts after whatever it heard last.
            let keep = words(&self.tokens).last().map_or(all, |word| word.end);
            Some((keep, later.iter().position(new).unwrap_or(later.len())))
        }
    }

    /// The text so far and what a glimpse heard after it.
    fn text_with_glimpse(&mut self, pass: &Pass, tokens: Vec<Token>) -> String {
        if self.tokens.is_empty() && tokens.is_empty() {
            // It may have caught only half a word.
            self.glimpsed = 0;
        }
        let (offset, tokens) = pass.in_dictation(tokens);
        let whole = pass.audio.start <= self.beginning();
        let (keep, skip) = self
            .splice(&tokens, offset, whole)
            .unwrap_or((self.tokens.len(), tokens.len()));
        text(self.tokens[..keep].iter().chain(&tokens[skip..]))
    }

    fn silent_before(&self, token: usize) -> bool {
        let (Some(next), Some(before)) = (self.tokens.get(token), token.checked_sub(1)) else {
            return false;
        };
        next.start_cs >= self.tokens[before].end_cs + LONG_SILENCE_CS
    }

    fn text(&self) -> String {
        text(self.tokens.iter())
    }
}

fn text<'a>(tokens: impl Iterator<Item = &'a Token>) -> String {
    let text: String = tokens.map(|token| token.text.as_str()).collect();
    text.trim().to_string()
}

impl Token {
    fn is_word_start(&self) -> bool {
        self.text.starts_with(' ')
    }
}

/// How probable the engine finds a text, as the average of its tokens without punctuation. Zero if
/// there are none. Not their product, which would favour a text that lacks a word.
fn certainty(tokens: &[Token]) -> f32 {
    let (product, count) = tokens
        .iter()
        .filter(|token| token.text.contains(char::is_alphanumeric))
        .fold((1.0, 0), |(product, count), token| {
            (product * token.probability, count + 1)
        });
    if count == 0 {
        0.0
    } else {
        f32::powf(product, 1.0 / count as f32)
    }
}

struct Word {
    /// Lowercase letters and digits only, since passes can differ in the rest.
    letters: String,
    start_cs: usize,
    start: usize,
    /// The first token after the word, which can be punctuation.
    end: usize,
}

fn words(tokens: &[Token]) -> Vec<Word> {
    let mut words: Vec<Word> = Vec::new();
    for (index, token) in tokens.iter().enumerate() {
        if token.is_word_start() || words.is_empty() {
            words.push(Word {
                letters: String::new(),
                start_cs: token.start_cs,
                start: index,
                end: index,
            });
        }
        let letters = token.text.chars().filter(|c| c.is_alphanumeric());
        let letters: String = letters.flat_map(char::to_lowercase).collect();
        if let (Some(word), false) = (words.last_mut(), letters.is_empty()) {
            word.letters.push_str(&letters);
            word.end = index + 1;
        }
    }
    words.retain(|word| !word.letters.is_empty());
    words
}

/// How many tokens to keep before the first word of a later text.
fn words_before(tokens: &[Token], later: &[Token]) -> usize {
    /// The time of the same word can differ more here, since one of the texts ends or starts with it.
    const SAME_WORD_CS: usize = 50;
    /// A word this close is more likely the same one, misheard or cut off, than another short word.
    const ANY_WORD_CS: usize = 36;
    let earlier = words(tokens);
    let letter = |token: &Token| token.text.chars().find(|c| c.is_alphanumeric());
    let (Some(next), Some(initial)) = (
        words(later).into_iter().next(),
        later.iter().find_map(letter),
    ) else {
        return tokens.len();
    };
    let apart = |word: &&Word| word.start_cs.abs_diff(next.start_cs);
    // The user may have repeated it, so only the closest one is the same.
    let same = earlier
        .iter()
        .filter(|word| word.letters == next.letters && apart(word) <= SAME_WORD_CS)
        .min_by_key(apart);
    let limit = if same.is_some() { 1 } else { ANY_WORD_CS };
    let reached = |word: &&Word| next.start_cs.saturating_sub(word.start_cs) < limit;
    let first = same.into_iter().chain(earlier.iter().find(reached));
    let keep = first.map(|word| word.start).min().unwrap_or(tokens.len());
    // Within a sentence, leave out the full stop the engine puts after whatever it heard last.
    let last = earlier.iter().rfind(|word| word.end <= keep);
    let full_stop = |token: &Token| token.text.chars().all(|c| ".!?…".contains(c));
    last.filter(|word| initial.is_lowercase() && tokens[word.end..keep].iter().all(full_stop))
        .map_or(keep, |word| word.end)
}

/// Finds two neighbouring words that both texts have at the same time. Returns how many tokens of
/// the earlier text to keep and how many of the later one to skip.
fn joint(earlier: &[Token], later: &[Token]) -> Option<(usize, usize)> {
    let target = earlier.last()?.end_cs.saturating_sub(EDGE_CS);
    let (earlier, later) = (words(earlier), words(later));
    let same = |a: &Word, b: &Word| {
        a.letters == b.letters && a.start_cs.abs_diff(b.start_cs) <= TIME_TOLERANCE_CS
    };
    let pairs = earlier.windows(2).flat_map(|a| {
        let matches = later
            .windows(2)
            .filter(move |b| same(&a[0], &b[0]) && same(&a[1], &b[1]));
        matches.map(move |b| (a, b))
    });
    // If the user repeats a word, several pairs have the same letters. The times tell them apart.
    pairs
        .min_by_key(|(a, b)| {
            let apart = |word: usize| a[word].start_cs.abs_diff(b[word].start_cs);
            (a[1].start_cs.abs_diff(target), apart(0) + apart(1))
        })
        .map(|(a, b)| (a[1].end, b[1].end))
}

/// Whether the later text has nothing at all where the earlier one has several words in a row.
fn skips_words(earlier: &[Token], later: &[Token]) -> bool {
    const SEVERAL: usize = 4;
    const NEARBY_CS: usize = 50;
    let later = words(later);
    let mut missing = 0;
    words(earlier).iter().any(|word| {
        let near = |other: &Word| other.start_cs.abs_diff(word.start_cs) <= NEARBY_CS;
        missing = if later.iter().any(near) {
            0
        } else {
            missing + 1
        };
        missing >= SEVERAL
    })
}

fn to_sample(cs: usize) -> usize {
    cs * SAMPLE_RATE / 100
}

fn level(slice: &[i16]) -> f32 {
    let energy: f64 = slice.iter().map(|&s| f64::from(s) * f64::from(s)).sum();
    let mean = energy / slice.len() as f64 / (32_768.0 * 32_768.0);
    (10.0 * mean.max(1e-10).log10()) as f32
}

#[cfg(test)]
mod tests {
    use std::{
        sync::{Arc, Mutex},
        time::Duration,
    };

    use async_trait::async_trait;

    use super::{Dictation, LiveTranscription, Purpose, SpeechDecoder, Token, SAMPLE_RATE};
    use crate::errors::TranscriptionError;

    /// Stands in for the engine. Each word is a tone whose loudness says which word it is. Like a
    /// real engine, it ends a sentence at a long gap and at the end of whatever it is given.
    #[derive(Default)]
    struct ToneDecoder {
        passes: Mutex<Vec<usize>>,
        /// The most calls at the same time it had to get ready for.
        ready: Mutex<usize>,
        broken: bool,
        /// Hears different words in every pass.
        unsteady: bool,
    }

    #[async_trait]
    impl SpeechDecoder for ToneDecoder {
        fn warm_up(&self, count: usize) {
            let mut ready = self.ready.lock().unwrap();
            *ready = count.max(*ready);
        }

        async fn decode(&self, samples: Vec<i16>) -> Result<Vec<Token>, TranscriptionError> {
            let mut passes = self.passes.lock().unwrap();
            passes.push(samples.len());
            let accent = if self.unsteady {
                passes.len().to_string()
            } else {
                String::new()
            };
            if self.broken {
                return Err(TranscriptionError::Failed);
            }
            let mut words: Vec<(usize, usize, i16)> = Vec::new();
            for (index, sample) in samples.iter().enumerate().filter(|(_, s)| s.abs() >= 1_000) {
                match words.last_mut() {
                    Some((_, end, _)) if index - *end < ms(60) => *end = index,
                    _ => words.push((index, index, sample.abs())),
                }
            }
            let mut tokens = Vec::new();
            for (index, &(start, end, loudness)) in words.iter().enumerate() {
                let next = words.get(index + 1).map(|word| word.0);
                let cs = |sample: usize| sample * 100 / SAMPLE_RATE;
                tokens.push(Token {
                    text: format!(" w{}{accent}", loudness / 1_000),
                    start_cs: cs(start),
                    end_cs: cs(end),
                    probability: 1.0,
                });
                if next.is_none_or(|next| next - end >= ms(600)) {
                    tokens.push(Token {
                        text: ".".to_string(),
                        start_cs: cs(end),
                        end_cs: cs(end),
                        probability: 1.0,
                    });
                }
            }
            Ok(tokens)
        }
    }

    fn ms(milliseconds: usize) -> usize {
        milliseconds * SAMPLE_RATE / 1_000
    }

    fn quiet(milliseconds: usize) -> Vec<i16> {
        (0..ms(milliseconds))
            .map(|i| if i % 2 == 0 { 8 } else { -8 })
            .collect()
    }

    fn say(words: std::ops::RangeInclusive<i16>) -> Vec<i16> {
        words
            .flat_map(|word| {
                let tone =
                    (0..ms(300)).map(move |i| word * 1_000 * if i % 2 == 0 { 1 } else { -1 });
                tone.chain(quiet(100))
            })
            .collect()
    }

    /// Sends audio in the small pieces a phone would, then finishes.
    async fn dictate(
        decoder: &Arc<ToneDecoder>,
        audio: &[Vec<i16>],
    ) -> (Result<String, TranscriptionError>, usize) {
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        for samples in audio.concat().chunks(ms(100)) {
            live.push(samples.to_vec());
            for _ in 0..5 {
                tokio::task::yield_now().await;
            }
        }
        let passes_while_talking = decoder.passes.lock().unwrap().len();
        (live.finish().await, passes_while_talking)
    }

    #[tokio::test]
    async fn the_text_is_ready_when_the_user_pauses_before_finishing() {
        let decoder = Arc::new(ToneDecoder::default());
        // The tap on Done is audible, but it is not speech.
        let tap = vec![9_000; ms(20)];
        let audio = [quiet(400), say(1..=3), quiet(400), tap, quiet(100)];
        let (text, passes_while_talking) = dictate(&decoder, &audio).await;
        assert_eq!(text.unwrap(), "w1 w2 w3.");
        assert_eq!(passes_while_talking, 1);
        assert_eq!(decoder.passes.lock().unwrap().len(), 1);
    }

    /// Hears another word, and is surer of it, if there is little quiet audio before the speech.
    struct Doubtful {
        passes: Mutex<Vec<usize>>,
        probability: f32,
        time: Duration,
        /// Cannot listen to a tight cut at all.
        broken: bool,
    }

    impl Doubtful {
        fn new(probability: f32) -> Self {
            Self {
                passes: Mutex::default(),
                probability,
                time: Duration::from_millis(70),
                broken: false,
            }
        }
    }

    #[async_trait]
    impl SpeechDecoder for Doubtful {
        fn warm_up(&self, _: usize) {}

        async fn decode(&self, samples: Vec<i16>) -> Result<Vec<Token>, TranscriptionError> {
            self.passes.lock().unwrap().push(samples.len());
            if !self.time.is_zero() {
                tokio::time::sleep(self.time).await;
            }
            let tight = samples.iter().position(|s| s.abs() >= 1_000) < Some(ms(90));
            if tight && self.broken {
                return Err(TranscriptionError::Failed);
            }
            let (text, probability) = if tight {
                (" yes", 0.6)
            } else {
                (" yaks", self.probability)
            };
            Ok(vec![Token {
                text: text.to_string(),
                start_cs: 0,
                end_cs: samples.len() * 100 / SAMPLE_RATE,
                probability,
            }])
        }
    }

    /// Speaks at normal speed. Returns the text and the length of every pass.
    async fn hesitate(decoder: Doubtful, audio: &[Vec<i16>]) -> (String, Vec<usize>) {
        let decoder = Arc::new(decoder);
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        for samples in audio.concat().chunks(ms(100)) {
            live.push(samples.to_vec());
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        let text = live.finish().await.unwrap();
        let passes = decoder.passes.lock().unwrap().clone();
        (text, passes)
    }

    fn sound(milliseconds: usize, loudness: i16) -> Vec<i16> {
        vec![loudness; ms(milliseconds)]
    }

    #[tokio::test(start_paused = true)]
    async fn a_doubtful_single_word_gets_a_second_opinion() {
        for (length, probability, pause, expected, count) in [
            (300, 0.5, 400, "yes", 2),
            (300, 0.7, 400, "yaks", 2),
            (300, 0.9, 400, "yaks", 1),
            // Not a single word.
            (1_300, 0.5, 400, "yaks", 1),
            // The user is done before it is ready, and does not have to wait for it.
            (300, 0.5, 200, "yaks", 2),
        ] {
            let audio = [quiet(400), sound(length, 9_000), quiet(pause)];
            let (text, passes) = hesitate(Doubtful::new(probability), &audio).await;
            assert_eq!((text.as_str(), passes.len()), (expected, count));
        }
    }

    #[tokio::test(start_paused = true)]
    async fn a_second_opinion_that_fails_changes_nothing() {
        let decoder = Doubtful {
            broken: true,
            ..Doubtful::new(0.5)
        };
        let audio = [quiet(400), sound(300, 9_000), quiet(400)];
        let (text, passes) = hesitate(decoder, &audio).await;
        assert_eq!((text.as_str(), passes.len()), ("yaks", 2));
    }

    #[tokio::test(start_paused = true)]
    async fn a_loud_word_after_a_soft_sentence_is_not_a_single_word() {
        // Next to the loud word, the sentence no longer counts as speech.
        let audio = [
            quiet(100),
            sound(3_900, 1_000),
            quiet(200),
            sound(1_000, 9_000),
            quiet(400),
        ];
        let (_, passes) = hesitate(Doubtful::new(0.5), &audio).await;
        assert!(
            passes.iter().all(|&length| length > ms(1_100)),
            "{passes:?}"
        );
    }

    #[tokio::test]
    async fn no_second_opinion_starts_after_the_user_is_done() {
        // Whether the audio or a pass is looked at first is random.
        for _ in 0..50 {
            let decoder = Arc::new(Doubtful {
                time: Duration::ZERO,
                ..Doubtful::new(0.5)
            });
            let live = LiveTranscription::start(decoder.clone(), |text| text);
            live.push([quiet(400), sound(300, 9_000), quiet(400)].concat());
            assert_eq!(live.finish().await.unwrap(), "yaks");
            assert_eq!(decoder.passes.lock().unwrap().len(), 1);
        }
    }

    #[test]
    fn a_short_word_before_the_first_word_is_kept() {
        let text = |words: &[(&str, usize)]| -> Vec<Token> {
            let word = |&(text, start_cs): &(&str, usize)| Token {
                text: format!(" {text}"),
                start_cs,
                end_cs: start_cs + 8,
                probability: 1.0,
            };
            words.iter().map(word).collect()
        };
        let later = text(&[("send", 88), ("it", 112)]);
        let opening = [("I", 0), ("said", 16), ("do", 32), ("not", 48)];
        assert_eq!(super::words_before(&text(&opening), &later), 4);
        // The first word itself, at a different time, and a part of it.
        for end in [("send", 40), ("s", 64)] {
            let earlier = [&opening[..3], &[end]].concat();
            assert_eq!(super::words_before(&text(&earlier), &later), 3);
        }
    }

    #[test]
    fn a_second_opinion_is_void_once_the_user_goes_on() {
        let word = |text: &str, probability| {
            vec![Token {
                text: format!(" {text}"),
                start_cs: 0,
                end_cs: 30,
                probability,
            }]
        };
        let start = || {
            let mut dictation = Dictation::default();
            dictation.push(&[quiet(400), sound(300, 9_000), quiet(200)].concat());
            let pass = dictation.next_pass().unwrap();
            (dictation, pass)
        };

        // While it runs.
        let (mut dictation, pass) = start();
        dictation.accept(&pass, word("yaks", 0.5));
        let second = dictation.next_pass().unwrap();
        assert_eq!(second.purpose, Purpose::SecondOpinion);
        dictation.push(&sound(200, 9_000));
        dictation.accept(&second, word("yes", 0.9));
        assert_eq!(dictation.text(), "yaks");

        // Before it starts, also if the later speech no longer counts as speech after a while.
        let (mut dictation, pass) = start();
        dictation.push(&sound(300, 1_000));
        dictation.accept(&pass, word("yaks", 0.5));
        for _ in 0..60 {
            let next = dictation.next_pass();
            assert!(next.is_none_or(|next| next.purpose != Purpose::SecondOpinion));
            dictation.push(&sound(100, 1_000));
        }
    }

    #[tokio::test]
    async fn a_soft_sentence_before_a_loud_one_is_kept_if_everything_arrives_at_once() {
        for _ in 0..50 {
            let decoder = Arc::new(ToneDecoder::default());
            let live = LiveTranscription::start(decoder.clone(), |text| text);
            // With so little silence, the loud sentence raises the level that counts as speech.
            live.push([quiet(800), sound(3_900, 1_000), quiet(200)].concat());
            live.push(sound(5_300, 9_000));
            assert_eq!(live.finish().await.unwrap(), "w1 w9.");
        }
    }

    #[test]
    fn a_word_repeated_before_the_first_word_is_kept() {
        let text = |words: &[(&str, usize)]| -> Vec<Token> {
            let word = |&(text, start_cs): &(&str, usize)| Token {
                text: format!(" {text}"),
                start_cs,
                end_cs: start_cs + 8,
                probability: 1.0,
            };
            words.iter().map(word).collect()
        };
        let earlier = [("it", 88), ("was", 112), ("very", 144), ("very", 168)];
        let later = text(&[("very", 168), ("quiet", 216)]);
        assert_eq!(super::words_before(&text(&earlier), &later), 3);
        // Nothing that the later text covers is kept, even if the same word comes after it.
        let earlier = [
            ("I", 24),
            ("told", 32),
            ("you", 48),
            ("go", 104),
            ("to", 128),
        ];
        let later = text(&[("to", 88), ("go", 104), ("to", 128), ("bed", 168)]);
        assert_eq!(super::words_before(&text(&earlier), &later), 3);
    }

    #[test]
    fn a_full_stop_before_the_first_word_is_kept_only_between_sentences() {
        let token = |text: &str, start_cs| Token {
            text: text.to_string(),
            start_cs,
            end_cs: start_cs + 8,
            probability: 1.0,
        };
        let earlier = [token(" Please", 0), token(" wait", 24), token(".", 32)];
        assert_eq!(super::words_before(&earlier, &[token(" We", 96)]), 3);
        assert_eq!(super::words_before(&earlier, &[token(" for", 96)]), 2);
        let earlier = [token(" Please", 0), token(" wait", 24), token(",", 32)];
        assert_eq!(super::words_before(&earlier, &[token(" for", 96)]), 3);
    }

    #[test]
    fn a_text_is_not_less_certain_for_having_more_words() {
        let words = |count: usize, probability| {
            let word = Token {
                text: " no".to_string(),
                start_cs: 0,
                end_cs: 16,
                probability,
            };
            super::certainty(&vec![word; count])
        };
        assert!(words(2, 0.8) > words(1, 0.7));
        assert_eq!(words(0, 0.8), 0.0);
    }

    #[test]
    fn a_repeated_word_is_joined_to_itself() {
        let no = |start_cs| Token {
            text: " no".to_string(),
            start_cs,
            end_cs: start_cs + 16,
            probability: 1.0,
        };
        let earlier = [no(304), no(328), no(352), no(456)];
        assert_eq!(super::joint(&earlier, &earlier), Some((3, 3)));
        // The second word alone would point to the wrong one here.
        let earlier = [no(320), no(352), no(376), no(456)];
        let later = [no(320), no(336), no(360), no(456)];
        assert_eq!(super::joint(&earlier, &later), Some((2, 2)));
    }

    #[tokio::test]
    async fn a_pause_inside_a_sentence_leaves_no_trace() {
        let decoder = Arc::new(ToneDecoder::default());
        let audio = [quiet(400), say(1..=2), quiet(350), say(3..=4)];
        let (text, _) = dictate(&decoder, &audio).await;
        assert_eq!(text.unwrap(), "w1 w2 w3 w4.");
    }

    #[tokio::test]
    async fn a_long_dictation_leaves_little_to_do_at_the_end() {
        let decoder = Arc::new(ToneDecoder::default());
        let sentence = [say(1..=4), quiet(700)].concat();
        let audio = [quiet(400), sentence.repeat(20), say(5..=7)];
        let (text, _) = dictate(&decoder, &audio).await;
        let expected = format!("{}w5 w6 w7.", "w1 w2 w3 w4. ".repeat(20));
        assert_eq!(text.unwrap(), expected);
        let passes = decoder.passes.lock().unwrap();
        assert!(passes.iter().all(|&length| length < 10 * SAMPLE_RATE));
    }

    #[tokio::test]
    async fn a_long_silence_is_not_listened_to_again() {
        let decoder = Arc::new(ToneDecoder::default());
        let audio = [
            quiet(400),
            say(1..=6),
            quiet(20_000),
            say(7..=9),
            quiet(400),
        ];
        let (text, _) = dictate(&decoder, &audio).await;
        assert_eq!(text.unwrap(), "w1 w2 w3 w4 w5 w6. w7 w8 w9.");
        let passes = decoder.passes.lock().unwrap();
        assert!(passes.iter().all(|&length| length < 4 * SAMPLE_RATE));
    }

    #[tokio::test]
    async fn texts_that_disagree_are_never_mixed() {
        let decoder = Arc::new(ToneDecoder {
            unsteady: true,
            ..ToneDecoder::default()
        });
        let audio = [
            quiet(400),
            say(1..=9),
            quiet(400),
            say(1..=9),
            quiet(400),
            say(1..=9),
        ];
        let (text, _) = dictate(&decoder, &audio).await;
        // Everything comes from one pass over the whole dictation, the only text sure to be whole.
        let accent = decoder.passes.lock().unwrap().len();
        let sentence: Vec<_> = (1..=9).map(|word| format!("w{word}{accent}")).collect();
        assert_eq!(text.unwrap(), format!("{0} {0} {0}.", sentence.join(" ")));
    }

    #[tokio::test]
    async fn a_sudden_change_in_volume_loses_nothing() {
        let scale = |samples: Vec<i16>, percent: i16| -> Vec<i16> {
            samples
                .iter()
                .map(|s| (i32::from(*s) * i32::from(percent) / 100) as i16)
                .collect()
        };
        // The words stay above what the stand-in engine can hear, 20 dB apart.
        let (loud, soft) = (scale(say(11..=13), 100), scale(say(11..=13), 10));
        for audio in [[loud.clone(), soft.clone()], [soft, loud]] {
            let decoder = Arc::new(ToneDecoder::default());
            let audio = [
                quiet(400),
                audio[0].clone(),
                quiet(500),
                audio[1].clone(),
                quiet(400),
            ];
            let words = dictate(&decoder, &audio).await.0.unwrap();
            assert_eq!(words.split_whitespace().count(), 6, "{words}");
        }
    }

    #[tokio::test]
    async fn speech_that_does_not_stand_out_is_still_transcribed() {
        let decoder = Arc::new(ToneDecoder::default());
        // No quiet moment at all, so there is no telling speech from background.
        let audio = [vec![2_000; ms(900)]];
        let (text, passes_while_talking) = dictate(&decoder, &audio).await;
        assert_eq!(text.unwrap(), "w2.");
        assert_eq!(passes_while_talking, 0);
    }

    #[tokio::test(start_paused = true)]
    async fn a_lost_connection_frees_the_engine() {
        let decoder = Arc::new(ToneDecoder::default());
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        live.push(say(1..=3));
        tokio::time::sleep(super::MAX_SILENT_CONNECTION * 2).await;
        // The task held the other reference.
        assert_eq!(Arc::strong_count(&decoder), 1);
        assert!(live.finish().await.is_err());
    }

    #[tokio::test]
    async fn an_engine_failure_is_reported_so_the_whole_recording_can_be_used() {
        let decoder = Arc::new(ToneDecoder {
            broken: true,
            ..ToneDecoder::default()
        });
        let audio = [quiet(400), say(1..=3), quiet(400)];
        assert!(dictate(&decoder, &audio).await.0.is_err());
    }

    /// Gives the same answers as the tone engine, except where a test overrides one pass.
    struct Scripted {
        tones: ToneDecoder,
        /// Which pass to override, and how many of its tokens to return.
        short: Vec<(usize, usize)>,
        /// Words with these numbers are missing from every pass but the first that has them.
        skipped: std::ops::RangeInclusive<usize>,
        /// A pass, and how many words are missing from its start.
        opening: (usize, usize),
    }

    #[async_trait]
    impl SpeechDecoder for Scripted {
        fn warm_up(&self, _: usize) {}

        async fn decode(&self, samples: Vec<i16>) -> Result<Vec<Token>, TranscriptionError> {
            let mut tokens = self.tones.decode(samples).await?;
            let pass = self.tones.passes.lock().unwrap().len();
            if pass > 2 {
                tokens.retain(|token| {
                    let word = token.text.trim_start_matches(" w").parse();
                    word.map_or(true, |word| !self.skipped.contains(&word))
                });
            }
            if pass == self.opening.0 {
                tokens.drain(..self.opening.1);
            }
            if let Some((_, keep)) = self.short.iter().find(|(number, _)| *number == pass) {
                tokens.truncate(*keep);
            }
            Ok(tokens)
        }
    }

    async fn scripted(short: Vec<(usize, usize)>, audio: &[Vec<i16>]) -> (String, Vec<usize>) {
        listen(short, 0..=0, (0, 0), audio).await
    }

    async fn listen(
        short: Vec<(usize, usize)>,
        skipped: std::ops::RangeInclusive<usize>,
        opening: (usize, usize),
        audio: &[Vec<i16>],
    ) -> (String, Vec<usize>) {
        let decoder = Arc::new(Scripted {
            tones: ToneDecoder::default(),
            short,
            skipped,
            opening,
        });
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        for samples in audio.concat().chunks(ms(100)) {
            live.push(samples.to_vec());
            for _ in 0..5 {
                tokio::task::yield_now().await;
            }
        }
        let text = live.finish().await.unwrap();
        let passes = decoder.tones.passes.lock().unwrap().clone();
        (text, passes)
    }

    #[tokio::test]
    async fn a_short_sentence_after_a_long_silence_does_not_start_over() {
        let audio = [
            quiet(400),
            say(1..=30),
            quiet(12_000),
            say(1..=2),
            quiet(400),
            say(3..=4),
        ];
        let (text, passes) = scripted(vec![], &audio).await;
        assert!(text.ends_with("w29 w30. w1 w2 w3 w4."), "{text}");
        assert!(*passes.last().unwrap() < 7 * SAMPLE_RATE, "{passes:?}");
    }

    #[tokio::test]
    async fn a_long_silence_at_the_end_needs_no_more_work() {
        let audio = [quiet(400), say(1..=9), quiet(40_000)];
        let (text, passes) = scripted(vec![], &audio).await;
        assert_eq!(text, "w1 w2 w3 w4 w5 w6 w7 w8 w9.");
        assert!(passes.iter().all(|&length| length < 5 * SAMPLE_RATE));
    }

    #[tokio::test]
    async fn speech_the_engine_stopped_before_is_listened_to_again() {
        let audio = [quiet(400), say(1..=30), quiet(400), say(1..=9)];
        let (whole, _) = scripted(vec![], &audio).await;
        for pass in 2..=3 {
            for keep in [0, 3] {
                let (text, passes) = scripted(vec![(pass, keep)], &audio).await;
                assert_eq!(text, whole, "pass {pass}, {keep} tokens, {passes:?}");
            }
        }
    }

    #[tokio::test]
    async fn a_sentence_that_later_passes_skip_is_kept() {
        let audio = [quiet(400), say(1..=30)];
        let (whole, _) = scripted(vec![], &audio).await;
        // Heard by the first two passes, near the end of the second.
        let (text, passes) = listen(vec![], 14..=20, (0, 0), &audio).await;
        assert_eq!(text, whole, "{passes:?}");
    }

    #[tokio::test]
    async fn an_opening_phrase_the_engine_skipped_is_recovered() {
        let long = [quiet(400), say(1..=12), quiet(300), say(13..=16)];
        // Here the pass that skips the phrase is also the last one.
        let short = [quiet(400), say(1..=7)];
        for audio in [&long[..], &short[..]] {
            let (whole, passes) = listen(vec![], 0..=0, (0, 0), audio).await;
            let (text, more_passes) = listen(vec![], 0..=0, (1, 4), audio).await;
            assert_eq!(text, whole);
            assert_eq!(more_passes.len(), passes.len() + 1);
        }
    }

    #[tokio::test]
    async fn an_opening_phrase_that_was_heard_is_not_lost_to_a_pass_that_skips_it() {
        let audio = [quiet(200), say(1..=3), quiet(300), say(4..=8)];
        let (whole, _) = scripted(vec![], &audio).await;
        let (text, _) = listen(vec![], 0..=0, (2, 3), &audio).await;
        assert_eq!(text, whole);
    }

    /// Works at the pace of a real engine.
    #[derive(Default)]
    struct Slow(ToneDecoder);

    #[async_trait]
    impl SpeechDecoder for Slow {
        fn warm_up(&self, _: usize) {}

        async fn decode(&self, samples: Vec<i16>) -> Result<Vec<Token>, TranscriptionError> {
            let time = Duration::from_millis(100 + samples.len() as u64 / 80);
            let tokens = self.0.decode(samples).await;
            tokio::time::sleep(time).await;
            tokens
        }
    }

    async fn speak(audio: &[i16]) -> (String, Vec<usize>) {
        let decoder = Arc::new(Slow::default());
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        for samples in audio.chunks(ms(100)) {
            live.push(samples.to_vec());
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
        let text = live.finish().await.unwrap();
        let passes = decoder.0.passes.lock().unwrap().clone();
        (text, passes)
    }

    #[tokio::test(start_paused = true)]
    async fn a_noise_before_the_speech_costs_one_short_pass() {
        // As loud as the words, but the stand-in engine hears nothing in it.
        let noise: Vec<i16> = quiet(600).iter().map(|sample| sample * 120).collect();
        let speech = [say(1..=6), quiet(400), say(7..=9)].concat();
        let still = [quiet(1_100), speech.clone()].concat();
        let noisy = [quiet(400), noise, quiet(100), speech].concat();
        // The user may stop at any time, also during that pass.
        for end in (ms(2_000)..=noisy.len()).step_by(ms(100)) {
            let (text, passes) = speak(&still[..end]).await;
            let (noisy_text, noisy_passes) = speak(&noisy[..end]).await;
            assert_eq!(noisy_text, text);
            assert_eq!(noisy_passes.len(), passes.len() + 1);
            assert!(noisy_passes[1] < SAMPLE_RATE, "{noisy_passes:?}");
            assert_eq!(noisy_passes[2..], passes[1..]);
        }
    }

    #[tokio::test]
    async fn work_stays_bounded_if_the_texts_of_a_long_dictation_never_agree() {
        let decoder = Arc::new(ToneDecoder {
            unsteady: true,
            ..ToneDecoder::default()
        });
        // Longer than the first eight doublings of the overlap, which used to repeat forever.
        let audio = [say(1..=9).repeat(220), quiet(600), say(1..=3)];
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        for samples in audio {
            live.push(samples);
            for _ in 0..9 {
                tokio::task::yield_now().await;
            }
        }
        let words = live.finish().await.unwrap().split_whitespace().count();
        assert_eq!(words, 9 * 220 + 3);
        let passes = decoder.passes.lock().unwrap();
        assert!(
            passes.iter().all(|&length| length < 45 * SAMPLE_RATE),
            "{passes:?}"
        );
    }

    /// Whatever was said before, a pass only repeats a few seconds of it.
    #[test]
    fn a_drawn_out_word_does_not_start_the_whole_dictation_over() {
        let mut dictation = Dictation::default();
        dictation.push(&quiet(400));
        for _ in 0..60 {
            dictation.push(&say(1..=3));
        }
        let word = |text: &str, start_cs: usize, end_cs: usize| Token {
            text: format!(" {text}"),
            start_cs,
            end_cs,
            probability: 1.0,
        };
        // Without a gap between the words, as in fluent speech.
        dictation.tokens = (0..226)
            .map(|index| word("word", 40 + index * 30, 70 + index * 30))
            .collect();
        dictation.tokens.push(word("sooo", 6_820, 7_240));
        dictation.heard = 7_240 * SAMPLE_RATE / 100;
        dictation.push(&say(1..=3));
        dictation.push(&quiet(400));
        let pass = dictation.next_pass().unwrap();
        assert!(pass.audio.len() < 7 * SAMPLE_RATE, "{pass:?}");
    }

    /// As when the computer was busy with something else.
    #[tokio::test]
    async fn a_backlog_is_worked_off_in_parts() {
        let decoder = Arc::new(ToneDecoder::default());
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        live.push([quiet(400), say(1..=9).repeat(25), quiet(400)].concat());
        let words = live.finish().await.unwrap();
        assert_eq!(words.split_whitespace().count(), 9 * 25, "{words}");
        let passes = decoder.passes.lock().unwrap();
        assert!(passes.len() >= 5, "{passes:?}");
        assert!(passes.iter().all(|&length| length < 26 * SAMPLE_RATE));
    }

    /// In a noisy place nothing stands out as speech. The text still grows while the user is talking.
    #[tokio::test]
    async fn a_long_dictation_that_does_not_stand_out_is_transcribed_in_parts() {
        let decoder = Arc::new(ToneDecoder::default());
        let loud = |milliseconds: usize| vec![900; ms(milliseconds)];
        let word = |word: i16| [vec![word * 1_000; ms(300)], loud(100)].concat();
        let audio = [(1..=3).flat_map(word).collect::<Vec<_>>().repeat(50)];
        let (text, passes_while_talking) = dictate(&decoder, &audio).await;
        assert_eq!(text.unwrap().split_whitespace().count(), 150);
        assert!(passes_while_talking >= 5, "{passes_while_talking}");
        let passes = decoder.passes.lock().unwrap();
        assert!(passes.iter().all(|&length| length < 26 * SAMPLE_RATE));
    }

    #[tokio::test(start_paused = true)]
    async fn a_complete_dictation_can_wait_for_its_turn() {
        let decoder = Arc::new(ToneDecoder::default());
        let mut live = LiveTranscription::start(decoder.clone(), |text| text);
        live.push([quiet(400), say(1..=3)].concat());
        live.end_audio();
        tokio::time::sleep(super::MAX_SILENT_CONNECTION * 2).await;
        assert_eq!(live.finish().await.unwrap(), "w1 w2 w3.");
    }

    #[tokio::test]
    async fn glimpses_fill_the_preview_but_not_the_text() {
        // Nearly four seconds without a pause.
        let audio = [quiet(400), say(1..=9), quiet(400)];
        let unsteady = || {
            Arc::new(ToneDecoder {
                unsteady: true,
                ..ToneDecoder::default()
            })
        };
        let decoder = unsteady();
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        let mut previews = live.previews();
        let mut shown = Vec::new();
        for (index, samples) in audio.concat().chunks(ms(100)).enumerate() {
            live.push(samples.to_vec());
            for _ in 0..5 {
                tokio::task::yield_now().await;
            }
            if previews.has_changed().unwrap() {
                shown.push((index, previews.borrow_and_update().clone()));
            }
        }
        assert_eq!(shown[0], (8, "w11 w21.".to_string()));
        assert_eq!(shown[1], (28, "w12 w22 w32 w42 w52 w62 w72.".to_string()));
        // Every pass hears something else, so all words come from the same one, which is the last.
        let last = decoder.passes.lock().unwrap().len();
        let text: Vec<_> = (1..=9).map(|word| format!("w{word}{last}")).collect();
        assert_eq!(live.finish().await.unwrap(), text.join(" ") + ".");
        assert_eq!(*decoder.ready.lock().unwrap(), 2);

        // Without anyone to show it to, there is only that pass, and one model to load.
        let decoder = unsteady();
        dictate(&decoder, &audio).await.0.unwrap();
        assert_eq!(decoder.passes.lock().unwrap().len(), 1);
        assert_eq!(*decoder.ready.lock().unwrap(), 1);
    }

    #[tokio::test(start_paused = true)]
    async fn a_glimpse_does_not_keep_the_user_waiting() {
        let decoder = Arc::new(Doubtful {
            time: Duration::from_secs(1),
            ..Doubtful::new(0.9)
        });
        let live = LiveTranscription::start(decoder.clone(), |text| text);
        let _previews = live.previews();
        // The glimpse starts after half a second of speech, and the pass 160 ms after the last word.
        let audio = [quiet(400), sound(600, 9_000), quiet(200)].concat();
        for samples in audio.chunks(ms(20)) {
            live.push(samples.to_vec());
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
        assert_eq!(decoder.passes.lock().unwrap().len(), 2);
        let done = tokio::time::Instant::now();
        assert_eq!(live.finish().await.unwrap(), "yaks");
        assert!(done.elapsed() <= Duration::from_secs(1));
    }

    #[tokio::test(start_paused = true)]
    async fn publishes_polished_previews_before_audio_ends() {
        let decoder = Arc::new(ToneDecoder::default());
        let live = LiveTranscription::start(decoder, |text| text.replace("w1", "Kylian"));
        let mut previews = live.previews();
        live.push([quiet(400), say(1..=2), quiet(400)].concat());
        previews.changed().await.unwrap();
        assert_eq!(previews.borrow().as_str(), "Kylian w2.");

        live.push([say(3..=4), quiet(400)].concat());
        previews.changed().await.unwrap();
        assert_eq!(previews.borrow().as_str(), "Kylian w2 w3 w4.");
        assert_eq!(live.finish().await.unwrap(), "Kylian w2 w3 w4.");
    }
}
