use catalogue::LANGUAGES;
use catalogue::reader::{Book, Catalogue, isbn_of};
use std::collections::HashMap;
use std::fmt::Write;
use std::path::Path;

const SHARDS: u32 = 512;
const MAX_ISBNS: usize = 3;

fn isbns(catalogue: &Catalogue) -> HashMap<u32, Vec<u32>> {
    let mut owners: HashMap<u32, Vec<u32>> = HashMap::new();
    for segment in &catalogue.segments {
        for (isbn, local) in segment.isbn_owners() {
            owners.entry(segment.work(local)).or_default().push(isbn);
        }
    }
    owners
}

fn cover(book: &Book) -> String {
    if book.cover != 0 {
        return book.cover.to_string();
    }
    let Some(library) = &book.library_cover else {
        return String::new();
    };
    let prefix = ["", "d", "e", "i", "b"]
        .get(usize::from(library.source))
        .copied();
    prefix.map_or(String::new(), |prefix| format!("{prefix}{}", library.key))
}

fn write_language(source: &Path, output: &Path, language: &str) {
    let catalogue = Catalogue::open(source, language).expect("catalogue");
    if catalogue.work_count() == 0 {
        return;
    }
    let owners = isbns(&catalogue);
    let mut shards = vec![String::new(); SHARDS as usize];
    for &work in catalogue.works() {
        let Some(book) = catalogue.book(work) else {
            continue;
        };
        let cover = cover(&book);
        let numbers = owners.get(&work).map(Vec::as_slice).unwrap_or_default();
        let isbns: Vec<String> = numbers
            .iter()
            .rev()
            .take(MAX_ISBNS)
            .map(|&key| isbn_of(key))
            .collect();
        if cover.is_empty() && isbns.is_empty() {
            continue;
        }
        let shard = &mut shards[(work % SHARDS) as usize];
        writeln!(shard, "{work}\t{cover}\t{}", isbns.join(",")).unwrap();
    }
    let directory = output.join(language);
    std::fs::create_dir_all(&directory).unwrap();
    for (index, shard) in shards.iter().enumerate() {
        std::fs::write(directory.join(format!("{index}.tsv")), shard).unwrap();
    }
}

fn main() {
    let arguments: Vec<String> = std::env::args().skip(1).collect();
    let [source, output] = [&arguments[0], &arguments[1]].map(Path::new);
    for language in LANGUAGES {
        write_language(source, output, language);
        eprintln!("{language} done");
    }
}
