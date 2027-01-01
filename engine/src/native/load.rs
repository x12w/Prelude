//! The dependency graph for one immutable prediction snapshot. All parsing
//! runs on the loader thread. Retaining a draft pins only the old versions
//! of the components that changed, not a second copy of the entire bundle.
use super::{
    classics::Classics,
    continuations,
    correction::Repairs,
    data::{invalid, optional, read_blob, DictionaryId, Resources, Services, Table, Trie},
    dialogue::Dialogue,
    exact::ExactWords,
    files::{PredictionFile, PredictionFiles},
    initials::{Initials, NineSource},
    model::Model,
    phrases::Spans,
    segments::KeySource,
    spelling::Spelling,
    words::Words,
};
use std::{io, sync::Arc};

#[derive(Clone, Copy)]
struct Plan<'a> {
    next: &'a PredictionFiles,
    previous: Option<&'a Resources>,
}

impl Plan<'_> {
    // Successfully decoded optional data is reusable even on the first
    // switch. A tolerant cold start may also have skipped a bad file.
    fn parsed(self, present: impl FnOnce(&Resources) -> bool) -> Self {
        Self {
            previous: self.previous.filter(|old| old.validated || present(old)),
            ..self
        }
    }

    // Every component depends on the base version as well as the listed
    // inputs. Matching by a slot name alone would miss an A -> B -> A race.
    fn bind<T: Clone>(
        self,
        inputs: &[PredictionFile],
        get: impl FnOnce(&Resources) -> &T,
        load: impl FnOnce() -> io::Result<T>,
    ) -> io::Result<T> {
        match self.previous {
            Some(old) if self.next.unchanged(&old.sources, inputs) => Ok(get(old).clone()),
            _ => load(),
        }
    }
}

impl Resources {
    pub(super) fn read_files(
        files: &PredictionFiles,
        services: Arc<Services>,
        strict: bool,
        previous: Option<&Self>,
    ) -> io::Result<Arc<Self>> {
        use PredictionFile as File;
        files.validate()?;
        let plan = Plan {
            next: files,
            previous,
        };
        // A tolerant first launch can skip broken optional data and defer
        // loading networks. Do not reuse those omissions in a strict import.
        let checked = plan.parsed(|_| false);
        let dir = &files.base;
        let compact = dir.join("nine-initials.bin").try_exists()?;
        let model = plan.bind(
            &[File::Sentence],
            |s| &s.model,
            || Model::load(&files.path(File::Sentence)).map(Arc::new),
        )?;
        // Compact keyboards release the index record pool immediately.
        let exact = plan.parsed(|s| s.exact.is_some()).bind(
            &[File::Exact],
            |s| &s.exact,
            || {
                optional(&files.path(File::Exact), strict, |p| {
                    ExactWords::load(p, compact).map(Arc::new)
                })
            },
        )?;

        let words_file = files.path(File::Words);
        let spelling_file = files.path(File::Spelling);
        if strict
            && model.order() != 5
            && (words_file.try_exists()? || spelling_file.try_exists()?)
        {
            return Err(invalid("word and spelling models require WX05"));
        }
        let spans = dir.join("nine-spans.bin");
        let words = plan.parsed(|_| !compact).bind(
            &[File::Words, File::Sentence],
            |s| &s.words,
            || {
                if model.order() != 5 || !words_file.try_exists()? {
                    return Ok(None);
                }
                let mut net = Words::load(&words_file, compact)?;
                if compact {
                    net.spans = optional(&spans, strict, Spans::load)?;
                }
                Ok(Some(Arc::new(net)))
            },
        )?;
        if strict && (!compact || words.is_none()) && spans.try_exists()? {
            return Err(invalid("T9 spans require the nine-key and word models"));
        }
        let trie = plan.bind(
            &[File::Pinyin],
            |s| &s.trie,
            || Trie::parse(read_blob(&files.path(File::Pinyin), 32 << 20)?).map(Arc::new),
        )?;
        let dictionary = plan.bind(
            &[File::Pinyin],
            |s| &s.dictionary,
            || Ok(DictionaryId::new()),
        )?;
        let repairs = plan.bind(
            &[File::Pinyin],
            |s| &s.repairs,
            || Ok(Arc::new(Repairs::new(&trie))),
        )?;
        let spelling_inputs = &[File::Pinyin, File::Sentence, File::Spelling];
        let spelling = plan.bind(
            spelling_inputs,
            |s| &s.spelling,
            || {
                if model.order() == 5 && spelling_file.try_exists()? {
                    Spelling::load(&spelling_file, &trie, &model, compact)
                        .map(Arc::new)
                        .map(Some)
                } else {
                    Ok(None)
                }
            },
        )?;
        let initials = plan.bind(
            spelling_inputs,
            |s| &s.initials,
            || {
                let path = dir.join("initials.bin");
                match &spelling {
                    Some(s) if path.try_exists()? => {
                        Initials::load(&path, s).map(Arc::new).map(Some)
                    }
                    _ => Ok(None),
                }
            },
        )?;
        // Even the absence of a lazy resource must be frozen before the
        // host can recycle its on-disk slot.
        let keys = checked.bind(
            spelling_inputs,
            |s| &s.keys,
            || {
                let keys = KeySource::new(dir);
                if strict {
                    keys.prepare(&trie, initials.as_deref())?;
                }
                Ok(Arc::new(keys))
            },
        )?;
        let continuations = checked.bind(
            &[File::Pinyin, File::Continuation],
            |s| &s.continuations,
            || {
                let net = continuations::Source::new(files.path(File::Continuation));
                if strict {
                    net.prepare()?;
                }
                Ok(Arc::new(net))
            },
        )?;
        let nine = checked.bind(
            &[File::Pinyin, File::Words, File::Sentence],
            |s| &s.nine,
            || {
                let nine = NineSource::new(dir);
                if strict {
                    nine.prepare(&trie, words.as_deref())?;
                }
                Ok(Arc::new(nine))
            },
        )?;
        let dialogue = |role| {
            optional(&files.path(role), strict, |p| {
                Dialogue::load(p, &trie, role == File::Fields).map(Arc::new)
            })
        };
        let table = |role| Table::load(&files.path(role), role).map(Arc::new);
        Ok(Arc::new(Self {
            sources: files.clone(),
            validated: strict,
            services,
            dictionary,
            repairs,
            model,
            exact,
            words,
            spelling,
            initials,
            keys,
            continuations,
            nine,
            dialogue: plan.parsed(|s| s.dialogue.is_some()).bind(
                &[File::Pinyin, File::Dialogue],
                |s| &s.dialogue,
                || dialogue(File::Dialogue),
            )?,
            fields: plan.parsed(|s| s.fields.is_some()).bind(
                &[File::Pinyin, File::Fields],
                |s| &s.fields,
                || dialogue(File::Fields),
            )?,
            trie,
            classics: plan.parsed(|s| s.classics.is_some()).bind(
                &[File::Classics],
                |s| &s.classics,
                || {
                    optional(&files.path(File::Classics), strict, |p| {
                        Classics::load(p).map(Arc::new)
                    })
                },
            )?,
            rare: plan.bind(
                &[File::Rare],
                |s| &s.rare,
                || {
                    optional(&files.path(File::Rare), true, |p| {
                        Table::load(p, File::Rare).map(Arc::new)
                    })
                },
            )?,
            links: plan.bind(&[File::Links], |s| &s.links, || table(File::Links))?,
            wubi: plan.bind(&[File::Wubi], |s| &s.wubi, || table(File::Wubi))?,
        }))
    }
}
