#!/usr/bin/env python3
import argparse
import datetime
import io
import json
import math
import os
import random
import re
import shutil
import string
import subprocess
import sys
import tempfile
import time
import urllib.parse
import urllib.request
from functools import cache
from pathlib import Path
from xml.etree import ElementTree

import numpy
from PIL import Image, ImageChops, ImageDraw, ImageFilter

import tiles

PACKAGE = "dev.tn3w.shelf"
DATA = f"/data/data/{PACKAGE}/files"
ROOT = Path(__file__).resolve().parent.parent
STRINGS = ROOT / "app/src/main/res"
FASTLANE = ROOT / "app/fastlane/metadata/android"
DARK = ROOT / ".github/assets/screenshots/dark"
CACHE = Path(tempfile.gettempdir()) / "shelf-screenshots"
SERIAL = os.environ.get("SHELF_SERIAL", "emulator-5554")
AVD = os.environ.get("SHELF_AVD", "shelf-screenshots")
WORKER = "SHELF_WORKER" in os.environ
EMULATOR = Path(os.environ.get("ANDROID_HOME", Path.home() / "Android/Sdk")) / "emulator"
CAMERA = CACHE / f"camera-{SERIAL}.mp4"
APK = ROOT / "app/build/outputs/apk/github/debug/app-github-debug.apk"
SCREENS = ("1_home", "2_listen", "3_reader", "4_book", "5_wrapped", "6_library",
           "7_explore", "8_scan")
BOTTOM_HEAVY = {"2_listen", "5_wrapped"}
FORMATS = "EPUB · PDF · FB2 · CBZ · TXT"
DEMO = ["am", "broadcast", "-a", "com.android.systemui.demo", "-e", "command"]
DAY = 86_400_000
MINUTE = 60_000
DAILY_GOAL = 20
STREAK = 13
HISTORY = 24
CHAPTER = 2
STATUS_BAR = 137
SCENE_SIZE = (1440, 1920)
BOOK_HEIGHT = 700
BOOK_CENTER = 580
BAND_MARGIN = 60
SHEET_MARGIN = 130
SHEET_TITLE_TARGET = 1550
VIDEO_FRAMES = 40
PAGES = 24
SMALL_WORDS = {"a", "an", "and", "at", "for", "in", "of", "on", "the", "to", "with"}
NUMBERING = re.compile(r"^\s*(?:\w+\s+)?(?:[IVXLC]+|\d+)\s*[.:)]\s+", re.IGNORECASE)

SHELVES = dict(
    reading=[17091839, 16509148, 18203673, 24178205, 17370186],
    want=[46881, 2163649, 5819456, 46125, 49488, 7924103, 52114, 17370186],
    finished=[468431, 679358, 19096402, 103123, 471576, 63073, 85892],
)
SKIPPED = {82563, 82536, 82537, 82548, 82560, 82565, 82586, 244537, 17732}
ASIAN_SHELVES = dict(
    ja=dict(reading=[77746, 63073], want=[468431, 471576, 29983, 471565],
            finished=[166894, 262421, 1095427, 21177]),
    ko=dict(reading=[17091839, 5781992], want=[77746, 32466, 675783, 15992072],
            finished=[63073, 796465, 66554, 21177]),
    lv=dict(reading=[17091839, 24178205], want=[18766691, 18203673, 17332479, 7924103],
            finished=[19096402, 1230613, 103123, 274505]),
)


def wikisource(language, page):
    return f"https://ws-export.wmcloud.org/?lang={language}&format=epub-3&page={page}"


LOCALES = {
    "en": dict(chapter=6, folder="en-US", reader=(262421, 1661), copy=[
        ("Your books, offline", "No account · No ads"),
        ("Listen to audiobooks", "Your own files, with chapters"),
        ("Read your own files", FORMATS),
        ("Find any book", "Fast offline search"),
        ("Relive your reading year", "Stats, streaks and a yearly recap"),
        ("Switch from Goodreads", "Import shelves via CSV"),
        ("Discover your next read", "Picks made on your phone"),
        ("Scan any cover", "Recognized on your phone")]),
    "de": dict(chapter=2, folder="de", reader=(25397, 50965), copy=[
        ("Deine Bücher, offline", "Kein Konto · Keine Werbung"),
        ("Hör deine Hörbücher", "Eigene Dateien, mit Kapiteln"),
        ("Lies deine eigenen Dateien", FORMATS),
        ("Finde jedes Buch", "Schnelle Offline-Suche"),
        ("Dein Lesejahr im Rückblick", "Statistiken, Lesesträhnen, Jahresrückblick"),
        ("Wechsel von Goodreads", "Regale per CSV importieren"),
        ("Entdecke neue Bücher", "Tipps direkt auf dem Handy"),
        ("Scanne jedes Cover", "Erkannt auf dem Handy")]),
    "fr": dict(chapter=5, folder="fr", reader=(1064277, 32854), copy=[
        ("Vos livres, hors ligne", "Sans compte · Sans pub"),
        ("Écoutez vos livres audio", "Vos fichiers, avec chapitres"),
        ("Lisez vos fichiers", FORMATS),
        ("Trouvez vos livres", "Recherche rapide hors ligne"),
        ("Revivez votre année de lecture", "Stats, séries et bilan annuel"),
        ("Quittez Goodreads", "Import CSV de vos étagères"),
        ("Votre prochaine lecture", "Suggestions sur l’appareil"),
        ("Scannez une couverture", "Reconnue sur l’appareil")]),
    "es": dict(chapter=8, folder="es", reader=(503503, 44512), copy=[
        ("Tus libros, sin conexión", "Sin cuenta · Sin anuncios"),
        ("Escucha audiolibros", "Tus archivos, con capítulos"),
        ("Lee tus archivos", FORMATS),
        ("Encuentra cualquier libro", "Búsqueda rápida sin red"),
        ("Revive tu año lector", "Estadísticas, rachas y resumen anual"),
        ("Ven desde Goodreads", "Importa estantes en CSV"),
        ("Tu próxima lectura", "Sugerencias en tu móvil"),
        ("Escanea una portada", "Reconocida en tu móvil")]),
    "cs": dict(chapter=6, folder="cs", reader=(575625, 13083), copy=[
        ("Vaše knihy, offline", "Bez účtu · Bez reklam"),
        ("Poslouchejte audioknihy", "Vlastní soubory, s kapitolami"),
        ("Čtěte vlastní soubory", FORMATS),
        ("Najděte jakoukoli knihu", "Rychlé offline hledání"),
        ("Váš čtenářský rok", "Statistiky, série a roční souhrn"),
        ("Přejděte z Goodreads", "Import polic přes CSV"),
        ("Objevte další četbu", "Tipy přímo v telefonu"),
        ("Naskenujte jakoukoli obálku", "Rozpoznáno v telefonu")]),
    "et": dict(chapter=5, folder="et", reader=(24156, 43), scan=5819456, copy=[
        ("Sinu raamatud, offline", "Ilma konto ja reklaamita"),
        ("Kuula audioraamatuid", "Sinu failid, peatükkidega"),
        ("Loe oma faile", FORMATS),
        ("Leia iga raamat", "Kiire offline-otsing"),
        ("Sinu lugemisaasta", "Statistika, seeriad ja aastakokkuvõte"),
        ("Tule üle Goodreadsist", "Riiulite import CSV-ga"),
        ("Leia järgmine lugemine", "Soovitused sinu telefonis"),
        ("Skaneeri iga kaant", "Tuvastatakse telefonis")]),
    "fi": dict(chapter=6, folder="fi", reader=(262454, 32536), copy=[
        ("Kirjasi, offline", "Ei tiliä · Ei mainoksia"),
        ("Kuuntele äänikirjoja", "Omat tiedostot, lukuineen"),
        ("Lue omia tiedostoja", FORMATS),
        ("Löydä mikä tahansa kirja", "Nopea offline-haku"),
        ("Lukuvuotesi koosteena", "Tilastot, putket ja vuosikooste"),
        ("Vaihda Goodreadsista", "Tuo hyllyt CSV:llä"),
        ("Löydä seuraava luettava", "Suositukset puhelimessasi"),
        ("Skannaa mikä tahansa kansi", "Tunnistus puhelimessa")]),
    "ja": dict(chapter=1, folder="ja", scan=24034,
               reader=(1174972, wikisource("ja", "こゝろ")), titles={1174972: "こころ"}, copy=[
        ("あなたの本を、 オフラインで", "アカウントなし · 広告なし"),
        ("オーディオブックを 聴く", "自分のファイルを章ごとに"),
        ("自分のファイルを 読む", FORMATS),
        ("どんな本も すぐ見つかる", "高速オフライン検索"),
        ("あなたの 読書の一年", "統計・連続記録・年間まとめ"),
        ("Goodreads から乗り換え", "CSV で本棚をインポート"),
        ("次に読む本を 見つけよう", "スマホ上で作るおすすめ"),
        ("どんな表紙も スキャン", "スマホ上で認識")]),
    "ko": dict(chapter=6, folder="ko", reader=(468431, 64317), scan=102749, copy=[
        ("내 책, 오프라인으로", "계정 없음 · 광고 없음"),
        ("오디오북 듣기", "내 파일을 챕터별로"),
        ("내 파일 읽기", FORMATS),
        ("어떤 책이든 찾기", "빠른 오프라인 검색"),
        ("나의 독서 한 해", "통계 · 연속 기록 · 연말 결산"),
        ("Goodreads에서 옮기기", "CSV로 서재 가져오기"),
        ("다음 책 발견하기", "내 폰에서 만든 추천"),
        ("표지를 스캔하세요", "내 폰에서 인식")]),
    "lv": dict(chapter=6, folder="lv", reader=(85892, 345), copy=[
        ("Jūsu grāmatas, bezsaistē", "Bez konta · Bez reklāmām"),
        ("Klausieties audiogrāmatas", "Jūsu faili, ar nodaļām"),
        ("Lasiet savus failus", FORMATS),
        ("Atrodiet jebkuru grāmatu", "Ātra bezsaistes meklēšana"),
        ("Jūsu lasīšanas gads", "Statistika, sērijas un gada kopsavilkums"),
        ("Pārejiet no Goodreads", "Plauktu imports ar CSV"),
        ("Atklājiet nākamo grāmatu", "Ieteikumi jūsu tālrunī"),
        ("Skenējiet jebkuru vāku", "Atpazīts jūsu tālrunī")]),
    "pl": dict(chapter=6, folder="pl", reader=(262454, 34079), scan=49488, copy=[
        ("Twoje książki, offline", "Bez konta · Bez reklam"),
        ("Słuchaj audiobooków", "Własne pliki, z rozdziałami"),
        ("Czytaj własne pliki", FORMATS),
        ("Znajdź każdą książkę", "Szybkie wyszukiwanie offline"),
        ("Twój rok z książkami", "Statystyki, serie i podsumowanie roku"),
        ("Przejdź z Goodreads", "Import półek z CSV"),
        ("Odkryj następną lekturę", "Propozycje na Twoim telefonie"),
        ("Zeskanuj każdą okładkę", "Rozpoznawana na telefonie")]),
    "sv": dict(chapter=6, folder="sv",
               reader=(53919, wikisource("sv", "Tom_Sawyers_äventyr")), copy=[
        ("Dina böcker, offline", "Inget konto · Inga annonser"),
        ("Lyssna på ljudböcker", "Egna filer, med kapitel"),
        ("Läs dina egna filer", FORMATS),
        ("Hitta vilken bok som helst", "Snabb offlinesökning"),
        ("Ditt läsår i backspegeln", "Statistik, sviter och årssammanfattning"),
        ("Byt från Goodreads", "Importera hyllor via CSV"),
        ("Hitta nästa läsning", "Tips på din telefon"),
        ("Skanna vilket omslag som helst", "Känns igen på din telefon")]),
    "ru": dict(chapter=1, folder="ru-RU", catalogue="en",
               reader=(166952, wikisource("ru", "Белые_ночи_(Достоевский)")), titles={
        166952: "Белые ночи", 17091839: "Марсианин", 16509148: "Песнь Ахилла",
        46881: "Парк юрского периода", 2163649: "Автостопом по галактике",
        5819456: "Книжный вор", 46125: "Основание", 468431: "Великий Гэтсби",
        679358: "Коралина", 19096402: "Безмолвный пациент",
        103123: "451° по Фаренгейту"}, copy=[
        ("Ваши книги, офлайн", "Без аккаунта · Без рекламы"),
        ("Слушайте аудиокниги", "Свои файлы, с главами"),
        ("Читайте свои файлы", FORMATS),
        ("Найдите любую книгу", "Быстрый офлайн-поиск"),
        ("Ваш год в книгах", "Статистика, серии и итоги года"),
        ("Уходите из Goodreads", "Импорт полок через CSV"),
        ("Найдите что почитать", "Подборки на вашем телефоне"),
        ("Сканируйте любую обложку", "Распознаётся на телефоне")]),
    "pt-BR": dict(chapter=7, folder="pt-BR", catalogue="en",
                  reader=(1003017, 54829), titles={
        1003017: "Memórias Póstumas de Brás Cubas", 17091839: "Perdido em Marte",
        16509148: "A Canção de Aquiles", 2163649: "O Guia do Mochileiro das Galáxias",
        5819456: "A Menina que Roubava Livros", 46125: "Fundação",
        468431: "O Grande Gatsby", 19096402: "A Paciente Silenciosa"}, copy=[
        ("Seus livros, offline", "Sem conta · Sem anúncios"),
        ("Ouça audiolivros", "Seus arquivos, com capítulos"),
        ("Leia seus arquivos", FORMATS),
        ("Encontre qualquer livro", "Busca offline rápida"),
        ("Reviva seu ano de leitura", "Estatísticas, sequências e retrospectiva"),
        ("Saia do Goodreads", "Importe estantes via CSV"),
        ("Descubra sua próxima leitura", "Sugestões feitas no celular"),
        ("Escaneie qualquer capa", "Reconhecida no seu celular")]),
    "pt-PT": dict(chapter=8, folder="pt-PT", catalogue="en",
                  reader=(846513, 40409), titles={
        846513: "Os Maias", 17091839: "O Marciano", 16509148: "A Canção de Aquiles",
        46881: "Parque Jurássico", 2163649: "À Boleia pela Galáxia",
        5819456: "A Rapariga que Roubava Livros", 46125: "Fundação",
        468431: "O Grande Gatsby", 19096402: "A Paciente Silenciosa"}, copy=[
        ("Os seus livros, offline", "Sem conta · Sem anúncios"),
        ("Ouça audiolivros", "Os seus ficheiros, com capítulos"),
        ("Leia os seus ficheiros", FORMATS),
        ("Encontre qualquer livro", "Pesquisa rápida offline"),
        ("Reviva o seu ano de leitura", "Estatísticas, sequências e resumo anual"),
        ("Deixe o Goodreads", "Importe estantes via CSV"),
        ("Descubra a próxima leitura", "Sugestões feitas no telemóvel"),
        ("Digitalize qualquer capa", "Reconhecida no seu telemóvel")]),
    "it": dict(chapter=4, folder="it-IT", catalogue="en",
               reader=(1527356, 52484), titles={
        1527356: "Le avventure di Pinocchio", 17091839: "L’uomo di Marte",
        16509148: "La canzone di Achille",
        2163649: "Guida galattica per gli autostoppisti",
        5819456: "La bambina che salvava i libri", 46125: "Fondazione",
        468431: "Il grande Gatsby", 19096402: "La paziente silenziosa"}, copy=[
        ("I tuoi libri, offline", "Niente account · Niente pubblicità"),
        ("Ascolta audiolibri", "I tuoi file, con capitoli"),
        ("Leggi i tuoi file", FORMATS),
        ("Trova ogni libro", "Ricerca offline veloce"),
        ("Rivivi il tuo anno di lettura", "Statistiche, serie e riepilogo annuale"),
        ("Lascia Goodreads", "Importa gli scaffali da CSV"),
        ("Scopri la prossima lettura", "Consigli creati sul telefono"),
        ("Scansiona ogni copertina", "Riconosciuta sul telefono")]),
    "nl": dict(folder="nl-NL", catalogue="en", reader=(658280, 11024), titles={
        17091839: "De Marsman", 16509148: "Het lied van Achilles",
        2163649: "Het transgalactisch liftershandboek", 5819456: "De boekendief",
        468431: "De grote Gatsby", 19096402: "De stille patiënt"}, copy=[
        ("Je boeken, offline", "Geen account · Geen advertenties"),
        ("Luister audioboeken", "Eigen bestanden, met hoofdstukken"),
        ("Lees je eigen bestanden", FORMATS),
        ("Vind elk boek", "Snel offline zoeken"),
        ("Herbeleef je leesjaar", "Statistieken, reeksen en jaaroverzicht"),
        ("Stap over van Goodreads", "Planken importeren via CSV"),
        ("Ontdek je volgende boek", "Tips gemaakt op je telefoon"),
        ("Scan elke omslag", "Herkend op je telefoon")]),
    "hi": dict(chapter=0, folder="hi-IN",
               reader=(332076, wikisource("hi", "गोदान")), copy=[
        ("आपकी किताबें, ऑफ़लाइन", "कोई खाता नहीं, कोई विज्ञापन नहीं"),
        ("ऑडियोबुक सुनें", "अपनी फ़ाइलें, अध्यायों के साथ"),
        ("अपनी फ़ाइलें पढ़ें", FORMATS),
        ("कोई भी किताब खोजें", "तेज़ ऑफ़लाइन खोज"),
        ("आपका पढ़ाई का साल", "आँकड़े, सिलसिले और सालाना सारांश"),
        ("गुडरीड्स से आएँ", "सीएसवी से शेल्फ़ इम्पोर्ट करें"),
        ("अगली किताब खोजें", "आपके फ़ोन पर बने सुझाव"),
        ("कोई भी कवर स्कैन करें", "आपके फ़ोन पर पहचाना गया")]),
    "kn": dict(folder="kn-IN", catalogue="en", reader=(308575, 7164), copy=[
        ("ನಿಮ್ಮ ಪುಸ್ತಕಗಳು, ಆಫ್‌ಲೈನ್‌ನಲ್ಲಿ", "ಖಾತೆ ಇಲ್ಲ, ಜಾಹೀರಾತು ಇಲ್ಲ"),
        ("ಆಡಿಯೋಬುಕ್ ಕೇಳಿ", "ನಿಮ್ಮ ಫೈಲ್‌ಗಳು, ಅಧ್ಯಾಯಗಳೊಂದಿಗೆ"),
        ("ನಿಮ್ಮ ಫೈಲ್‌ಗಳನ್ನು ಓದಿ", FORMATS),
        ("ಯಾವುದೇ ಪುಸ್ತಕ ಹುಡುಕಿ", "ವೇಗದ ಆಫ್‌ಲೈನ್ ಹುಡುಕಾಟ"),
        ("ನಿಮ್ಮ ಓದಿನ ವರ್ಷ", "ಅಂಕಿಅಂಶ, ಸರಣಿಗಳು, ವಾರ್ಷಿಕ ಸಾರಾಂಶ"),
        ("ಗುಡ್‌ರೀಡ್ಸ್ ನಿಂದ ಬನ್ನಿ", "ಸಿಎಸ್‌ವಿ ಮೂಲಕ ಶೆಲ್ಫ್ ಆಮದು"),
        ("ಮುಂದಿನ ಪುಸ್ತಕ ಕಂಡುಕೊಳ್ಳಿ", "ನಿಮ್ಮ ಫೋನ್‌ನಲ್ಲೇ ಸಲಹೆಗಳು"),
        ("ಯಾವುದೇ ಮುಖಪುಟ ಸ್ಕ್ಯಾನ್ ಮಾಡಿ", "ನಿಮ್ಮ ಫೋನ್‌ನಲ್ಲೇ ಗುರುತಿಸಲಾಗುತ್ತದೆ")]),
    "ml": dict(folder="ml-IN", catalogue="en", titles={337453: "ഇന്ദുലേഖ"},
               reader=(337453, wikisource("ml", "ഇന്ദുലേഖ")), copy=[
        ("നിങ്ങളുടെ പുസ്തകങ്ങൾ, ഓഫ്‌ലൈനായി", "അക്കൗണ്ടില്ല, പരസ്യമില്ല"),
        ("ഓഡിയോബുക്കുകൾ കേൾക്കൂ", "നിങ്ങളുടെ ഫയലുകൾ, അധ്യായങ്ങളോടെ"),
        ("നിങ്ങളുടെ ഫയലുകൾ വായിക്കൂ", FORMATS),
        ("ഏത് പുസ്തകവും കണ്ടെത്തൂ", "വേഗത്തിലുള്ള ഓഫ്‌ലൈൻ തിരയൽ"),
        ("നിങ്ങളുടെ വായനാവർഷം", "സ്ഥിതിവിവരം, തുടർച്ചകൾ, വാർഷിക സംഗ്രഹം"),
        ("ഗുഡ്‌റീഡ്സ്-ൽ നിന്ന് മാറൂ", "സിഎസ്‌വി വഴി ഷെൽഫുകൾ ഇമ്പോർട്ട്"),
        ("അടുത്ത വായന കണ്ടെത്തൂ", "നിങ്ങളുടെ ഫോണിൽ തയ്യാറാക്കിയ നിർദേശങ്ങൾ"),
        ("ഏത് കവറും സ്കാൻ ചെയ്യൂ", "നിങ്ങളുടെ ഫോണിൽ തിരിച്ചറിയുന്നു")]),
    "ta": dict(folder="ta-IN", catalogue="en", titles={1040665: "சிலப்பதிகாரம்"},
               reader=(1040665, wikisource("ta", "சிலப்பதிகாரம்")), copy=[
        ("உங்கள் புத்தகங்கள், ஆஃப்லைனில்", "கணக்கு இல்லை, விளம்பரம் இல்லை"),
        ("ஒலிப்புத்தகங்களைக் கேளுங்கள்", "உங்கள் கோப்புகள், அத்தியாயங்களுடன்"),
        ("உங்கள் கோப்புகளைப் படியுங்கள்", FORMATS),
        ("எந்தப் புத்தகத்தையும் தேடுங்கள்", "வேகமான ஆஃப்லைன் தேடல்"),
        ("உங்கள் வாசிப்பு ஆண்டு", "புள்ளிவிவரம், தொடர்கள், ஆண்டுச் சுருக்கம்"),
        ("குட்ரீட்ஸ்-இலிருந்து மாறுங்கள்", "சிஎஸ்வி மூலம் அலமாரிகளை இறக்குமதி"),
        ("அடுத்த புத்தகத்தைக் கண்டறியுங்கள்", "உங்கள் போனில் உருவான பரிந்துரைகள்"),
        ("எந்த அட்டையையும் ஸ்கேன் செய்யுங்கள்", "உங்கள் போனில் அடையாளம்")]),
    "te": dict(folder="te-IN", reader=(1061327, wikisource("te", "కన్యాశుల్కము")), copy=[
        ("మీ పుస్తకాలు, ఆఫ్‌లైన్‌లో", "ఖాతా లేదు, ప్రకటనలు లేవు"),
        ("ఆడియోబుక్‌లు వినండి", "మీ ఫైళ్లు, అధ్యాయాలతో"),
        ("మీ ఫైళ్లు చదవండి", FORMATS),
        ("ఏ పుస్తకమైనా కనుగొనండి", "వేగవంతమైన ఆఫ్‌లైన్ శోధన"),
        ("మీ పఠన సంవత్సరం", "గణాంకాలు, వరుసలు, వార్షిక సారాంశం"),
        ("గుడ్‌రీడ్స్ నుండి మారండి", "సీఎస్‌వీ ద్వారా షెల్ఫ్‌లు దిగుమతి"),
        ("తదుపరి పుస్తకం కనుగొనండి", "మీ ఫోన్‌లోనే సూచనలు"),
        ("ఏ కవర్‌నైనా స్కాన్ చేయండి", "మీ ఫోన్‌లోనే గుర్తింపు")]),
    "zh": dict(folder="zh-CN",
               reader=(659071892, wikisource("zh", "彷徨")), copy=[
        ("你的书, 离线可用", "无需账号 · 没有广告"),
        ("收听有声书", "你自己的文件,按章节播放"),
        ("阅读你的文件", FORMATS),
        ("找到 任何一本书", "快速离线搜索"),
        ("回顾你的 阅读年", "统计、连续记录和年度回顾"),
        ("从 Goodreads 迁移", "通过 CSV 导入书架"),
        ("发现 下一本好书", "在手机上生成的推荐"),
        ("扫描任意封面", "在手机上识别")]),
}
NATIVE_SCRIPT = {"ja", "ko", "zh", "hi", "te"}


def log(message):
    print(time.strftime("%H:%M:%S"), message, flush=True)


def download(url, path):
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        address = urllib.parse.quote(url, safe=":/?&=%")
        headers = {"User-Agent": "shelf-screenshots"}
        request = urllib.request.Request(address, headers=headers)
        with urllib.request.urlopen(request, timeout=300) as response:
            path.write_bytes(response.read())
    return path


def catalogue_of(language):
    return LOCALES[language].get("catalogue", language)


def catalogue_packs(languages):
    gradle = (ROOT / "app/build.gradle.kts").read_text()
    release = re.search(r'catalogueRelease = "([^"]+)"', gradle)[1]
    base = f"https://github.com/shelf-books/android/releases/download/{release}"
    folder = CACHE / release
    manifest = json.loads(download(f"{base}/manifest.json", folder / "manifest.json")
                          .read_text())
    wanted = {catalogue_of(language) for language in languages}
    for segment in manifest["segments"]:
        if segment["language"] in wanted:
            download(segment["url"], folder / f"{segment['id']}.bin")
    return folder


def epub(source):
    if isinstance(source, int):
        source = f"https://www.gutenberg.org/ebooks/{source}.epub3.images"
    name = re.sub(r"\W+", "-", source.split("//")[1])
    return download(source, CACHE / "books" / f"{name}.epub")


def silence():
    path = CACHE / "silence.m4a"
    if not path.exists():
        subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-f", "lavfi",
                        "-i", "anullsrc=r=8000:cl=mono", "-t", "900",
                        "-c:a", "aac", "-b:a", "8k", path], check=True)
    return path


def wanted_works(language):
    locale = LOCALES[language]
    shelves = ASIAN_SHELVES.get(language, SHELVES)
    return [locale["reader"][0], locale.get("scan", 0), *sum(shelves.values(), [])]


def catalogue_books(languages, packs):
    requests = {language: dict(catalogue=catalogue_of(language),
                               works=wanted_works(language),
                               epub=str(epub(LOCALES[language]["reader"][1])))
                for language in languages}
    request, answer = CACHE / "books-request.json", CACHE / "books.json"
    if WORKER:
        return json.loads(answer.read_text())
    request.write_text(json.dumps(requests))
    arguments = f"{packs} {request} {answer}"
    subprocess.run(["./gradlew", "-q", "screenshotBooks", f"--args={arguments}"],
                   cwd=ROOT, check=True)
    return json.loads(answer.read_text())


def chapter_title(title):
    title = NUMBERING.sub("", title).strip() or title
    if not title.isupper() or re.fullmatch(r"[IVXLC]+\.?", title):
        return title
    words = string.capwords(title.lower()).split()
    return " ".join(word.lower() if index and word.lower() in SMALL_WORDS else word
                    for index, word in enumerate(words))


def is_native(title, language):
    return language not in NATIVE_SCRIPT or any(char >= "\u0900" for char in title)


def shelves(language, found):
    locale = LOCALES[language]
    titles = locale.get("titles", {})
    books = {work: (work, titles.get(work, title.split(" ; ")[0]), author, cover)
             for work, title, author, cover in found["books"]}
    work, _, *own = locale["reader"]
    reader = books.get(work) or (work, *own, 0)
    used = {work}

    def take(works, count):
        chosen = [books[work] for work in works
                  if work in books and books[work][3] and work not in used][:count]
        used.update(book[0] for book in chosen)
        return chosen

    pools = ASIAN_SHELVES.get(language, SHELVES)
    popular = [tuple(book) for book in found["popular"]
               if book[0] not in SKIPPED and is_native(book[1], language)]
    books |= {book[0]: book for book in popular}
    fallback = [book[0] for book in popular]

    def fill(works, count):
        chosen = take(works, count)
        return chosen + take(fallback, count - len(chosen))

    reading, want = fill(pools["reading"], 2), fill(pools["want"], 4)
    finished = take(pools["finished"], 4)
    finished += take(fallback, HISTORY - len(finished))
    return dict(reader=reader, reading=reading, want=want, finished=finished,
                scan=books.get(locale.get("scan")) or want[0])


def finished_dates(count, today):
    start = datetime.date(today.year, 1, 4)
    span = (today - start).days - 6
    return [start + datetime.timedelta(days=span * (index + 1) // count)
            for index in range(count)]


def millis(day, hour=21):
    moment = datetime.datetime.combine(day, datetime.time(hour))
    return int(moment.timestamp() * 1000)


def entries(books, today):
    now = millis(today, 9)
    rated = random.Random(7)
    rows = [dict(work=book[0], shelf="Reading", title=book[1], author=book[2],
                 cover=book[3], updated=now - index * DAY, added=now - (index + 8) * DAY,
                 started=now - (index + 2) * 6 * DAY)
            for index, book in enumerate([books["reader"], *books["reading"]])]
    rows += [dict(work=book[0], shelf="Want", title=book[1], author=book[2],
                  cover=book[3], updated=now - (index + 3) * DAY,
                  added=now - (index + 3) * DAY)
             for index, book in enumerate(books["want"])]
    days = finished_dates(len(books["finished"]), today)
    rows += [dict(work=book[0], shelf="Read", title=book[1], author=book[2],
                  cover=book[3], rating=rated.choice([4, 5, 5, 5, 3, 4]),
                  updated=millis(day), finished=millis(day),
                  added=millis(day) - 30 * DAY,
                  started=millis(day) - rated.randint(4, 18) * DAY)
             for book, day in zip(reversed(books["finished"]), days)]
    return rows


def activity(today):
    pages = random.Random(today.year)
    start = datetime.date(today.year, 1, 1)
    count = (today - start).days + 1
    days = (start + datetime.timedelta(index) for index in range(count))
    choices = [0, 0, 12, 18, 24, 31, 38, 45, 52, 66]
    counts = {str(day): pages.choice(choices) for day in days}
    for index in range(STREAK):
        counts[str(today - datetime.timedelta(index))] = pages.randint(DAILY_GOAL + 2, 48)
    return {day: count for day, count in counts.items() if count}


def audiobook(reader, chapters, chapter):
    uri = f"file://{DATA}/audio/screenshots/silence.m4a"
    tracks = [dict(uri=uri, title=chapter_title(title),
                   millis=(14 + (index * 7 + len(title)) % 23) * MINUTE)
              for index, (title, _) in enumerate(chapters)]
    position = dict(tracks=tracks, track=chapter, millis=4 * MINUTE + 12_000)
    return {str(reader[0]): position}


def library_state(language, books, theme, today):
    now = millis(today, 9)
    settings = dict(onboarded=True, language=catalogue_of(language), theme=theme,
                    wallpaperColors=False, dailyGoal=DAILY_GOAL, checkUpdates=False,
                    catalogueUpdates=False, lastCatalogueCheck=now, lastAppCheck=now)
    return dict(entries=entries(books, today), settings=settings)


def reading_state(books, chapters, chapter, today):
    reader = books["reader"]
    section = chapters[chapter][1]
    pages = 240
    page = pages * chapter // max(1, len(chapters))
    progress = dict(file=f"{reader[0]}.epub", section=section, page=page, pages=pages)
    return dict(progress={str(reader[0]): progress}, activity=activity(today),
                audiobooks=audiobook(reader, chapters, chapter), listening=[reader[0]])


def adb(*arguments, timeout=120):
    command = ["adb", "-s", SERIAL, *map(str, arguments)]
    return subprocess.run(command, capture_output=True, timeout=timeout).stdout


def shell(*arguments):
    return adb("shell", *arguments).decode()


def push(source, target):
    adb("push", source, target)


def write_json(name, value):
    path = CACHE / f"{SERIAL}-{name}"
    path.write_text(json.dumps(value, ensure_ascii=False))
    return path


def push_packs(language, packs):
    present = shell("ls", f"{DATA}/catalogue").split()
    for pack in packs.glob(f"{catalogue_of(language)}-*.bin"):
        if pack.name not in present:
            push(pack, f"{DATA}/catalogue/{pack.name}")


def seed(language, books, chapters, theme, packs):
    today = datetime.date.today()
    reader = books["reader"]
    shell("am", "force-stop", PACKAGE)
    owner = shell("stat", "-c", "%U", f"/data/data/{PACKAGE}").strip()
    shell("rm", "-rf", f"{DATA}/datastore", f"{DATA}/books", f"{DATA}/audio")
    shell("mkdir", "-p", f"{DATA}/datastore", f"{DATA}/books", f"{DATA}/catalogue",
          f"{DATA}/audio/screenshots")
    library = write_json("library.json", library_state(language, books, theme, today))
    chapter = LOCALES[language].get("chapter", CHAPTER)
    reading = write_json("reading.json", reading_state(books, chapters, chapter, today))
    push(library, f"{DATA}/datastore/library.json")
    push(reading, f"{DATA}/datastore/reading.json")
    push(epub(LOCALES[language]["reader"][1]), f"{DATA}/books/{reader[0]}.epub")
    push(silence(), f"{DATA}/audio/screenshots/silence.m4a")
    push_packs(language, packs)
    shell("chown", "-R", f"{owner}:{owner}", DATA)
    shell("restorecon", "-R", DATA)
    shell("cmd", "locale", "set-app-locales", PACKAGE, "--locales", language)
    shell("pm", "grant", PACKAGE, "android.permission.CAMERA")


def launch():
    shell("am", "force-stop", PACKAGE)
    shell("monkey", "-p", PACKAGE, "-c", "android.intent.category.LAUNCHER", "1")


NODE = re.compile(r'text="([^"]*)"[^>]*content-desc="([^"]*)"[^>]*'
                  r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')


def nodes():
    xml = shell("uiautomator dump /sdcard/ui.xml > /dev/null && cat /sdcard/ui.xml")
    return NODE.findall(xml)


def wait(condition, timeout=30):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        current = nodes()
        found = condition(current)
        if found:
            return found
        dismiss_not_responding(current)
        time.sleep(0.3)
    raise TimeoutError(condition.__doc__)


def dismiss_not_responding(current):
    if any("isn't responding" in node[0] for node in current):
        shell("input", "tap", *center(find("Wait")(current)[0]))


def find(label, exact=True):
    def condition(current):
        return [node for node in current
                if (label in node[:2] if exact else label in node[0] + node[1])]
    condition.__doc__ = label
    return condition


def center(node):
    _, _, left, top, right, bottom = node
    return (int(left) + int(right)) // 2, (int(top) + int(bottom)) // 2


def tap(label, exact=True, timeout=30):
    shell("input", "tap", *center(wait(find(label, exact), timeout)[0]))


def open_until(label, target, attempts=3):
    for _ in range(attempts):
        tap(label)
        try:
            return wait(find(target), timeout=10)
        except TimeoutError:
            continue
    raise TimeoutError(target)


def back():
    shell("input", "keyevent", "BACK")


def screencap():
    return Image.open(io.BytesIO(adb("exec-out", "screencap", "-p"))).convert("RGB")


def changed(before, after):
    difference = ImageChops.difference(before, after).convert("L").point(
        lambda value: 255 if value > 24 else 0)
    return numpy.count_nonzero(numpy.asarray(difference)) / (after.width * after.height)


def settled(calm=3, timeout=30):
    time.sleep(1)
    previous, still = screencap(), 0
    deadline = time.monotonic() + timeout
    while still < calm and time.monotonic() < deadline:
        time.sleep(0.4)
        current = screencap()
        still = still + 1 if changed(previous, current) < 0.002 else 0
        previous = current
    return previous


def ink_height(image):
    gray = image.convert("L").crop((0, 300, image.width, image.height - 200))
    paper = gray.getpixel((0, 0))
    box = gray.point(lambda value: 255 if abs(value - paper) > 50 else 0).getbbox()
    return box[3] - box[1] if box else 0


def full_page():
    for _ in range(6):
        page = settled(calm=2)
        if ink_height(page) > 1500:
            return page
        shell("input", "tap", "1000", "1200")
    return page


@cache
def strings(language):
    folder = "values" if language == "en" else f"values-{android_folder(language)}"
    tree = ElementTree.parse(STRINGS / folder / "strings.xml")
    return {item.get("name"): item.text for item in tree.getroot().iter("string")}


def android_folder(language):
    code, _, region = language.partition("-")
    return f"{code}-r{region}" if region and region != "BR" else code


def label(language, name):
    return (strings(language).get(name) or strings("en")[name]).replace("\\'", "'")


def fragment(language, name):
    return max(re.split(r"%(?:\d\$)?[sd]", label(language, name)), key=len).strip()


def capture(language, books, folder):
    tabs = [label(language, name) for name in ("home", "library", "explore", "search")]
    reader = books["reader"]
    folder.mkdir(parents=True, exist_ok=True)

    def save(name, image):
        image.save(folder / f"{name}.png")
        log(f"{language}: {name}")

    launch()
    wait(find(reader[1]), timeout=120)
    open_until(reader[1], label(language, "sleep_timer"))
    save("2_listen", settled())
    back()
    save("3_reader", full_page())
    back()
    wait(find(tabs[0]))
    save("1_home", settled())

    open_until(tabs[1], books["want"][0][1])
    save("6_library", settled())

    open_until(books["reading"][0][1], books["reading"][0][2])
    save("4_book", settled())

    tap(tabs[2])
    time.sleep(2)
    save("7_explore", settled())

    tap(tabs[0])
    tap(fragment(language, "wrapped_banner"), exact=False)
    time.sleep(2)
    save("5_wrapped", settled(calm=2))
    launch()
    capture_scan(language, folder, tabs[3])


def capture_scan(language, folder, search):
    again = label(language, "scan_again")
    tap(search)
    tap(label(language, "scan"))
    started = time.monotonic()
    while not find(again)(nodes()):
        if time.monotonic() - started > 120:
            return log(f"{language}: cover not recognized")
        if time.monotonic() - started > 15:
            shell("input", "tap", "540", "800")
        time.sleep(2)
    screen = settled()
    lower = [int(node[3]) for node in nodes() if node[0] and int(node[3]) > 1200]
    save_scan = folder / "8_scan.png"
    screen.save(save_scan)
    (folder / "8_scan.txt").write_text(str(min(lower)))
    log(f"{language}: 8_scan")


def demo_mode():
    shell("settings", "put", "global", "sysui_demo_allowed", "1")
    shell(*DEMO, "exit")
    time.sleep(1)
    shell(*DEMO, "enter")
    shell(*DEMO, "clock", "-e", "hhmm", "0941")
    shell(*DEMO, "battery", "-e", "level", "100", "-e", "plugged", "false")
    shell(*DEMO, "network", "-e", "wifi", "show", "-e", "level", "4",
          "-e", "fully", "true")
    shell(*DEMO, "network", "-e", "mobile", "hide")
    shell(*DEMO, "notifications", "-e", "visible", "false")


def cover_image(cover):
    url = f"https://covers.openlibrary.org/b/id/{cover}-L.jpg"
    return Image.open(download(url, CACHE / "covers" / f"{cover}.jpg")).convert("RGB")


def wood():
    width, height = SCENE_SIZE
    noise = numpy.random.default_rng(7)
    streaks = Image.fromarray(noise.normal(128, 40, (height // 60, width)).clip(0, 255)
                              .astype("uint8")).resize(SCENE_SIZE, Image.BICUBIC)
    grain = numpy.asarray(streaks) / 255 - 0.5
    plank = numpy.arange(width) // 360
    tint = noise.uniform(-0.06, 0.06, plank.max() + 1)[plank]
    y, x = numpy.mgrid[0:height, 0:width] / height
    light = 1.12 - 0.3 * ((x - 0.37) ** 2 + (y - 0.3) ** 2)
    seam = numpy.where(numpy.arange(width) % 360 < 3, 0.55, 1.0)
    shade = (0.95 + 0.22 * grain + tint) * light * seam
    color = numpy.array([178, 128, 84]) * shade[..., None]
    return Image.fromarray(color.clip(0, 255).astype("uint8"))


def volume(cover):
    image = cover_image(cover)
    width = round(BOOK_HEIGHT * image.width / image.height)
    front = image.resize((width, BOOK_HEIGHT), Image.LANCZOS)
    sheet = Image.new("RGBA", (width + PAGES, BOOK_HEIGHT + PAGES))
    draw = ImageDraw.Draw(sheet)
    draw.rectangle((PAGES, PAGES, width + PAGES, BOOK_HEIGHT + PAGES), fill="#E9E1D0")
    for offset in range(4, PAGES, 4):
        draw.line((width + offset, offset, width + offset, BOOK_HEIGHT + offset),
                  fill="#CFC5B0")
        draw.line((offset, BOOK_HEIGHT + offset, width + offset, BOOK_HEIGHT + offset),
                  fill="#CFC5B0")
    sheet.paste(front, (0, 0))
    return sheet


def shadow_of(book):
    shadow = Image.new("RGBA", (book.width + 160, book.height + 160), (25, 12, 0, 0))
    mask = Image.new("L", shadow.size)
    mask.paste(book.getchannel("A").point(lambda alpha: alpha * 0.6), (80, 80))
    shadow.putalpha(mask)
    return shadow


def scene_frame(table, book, shadow, step):
    phase = 2 * math.pi * step / VIDEO_FRAMES
    angle = 4 + 2 * math.sin(phase)
    scale = 1 + 0.03 * math.sin(2 * phase)
    drift = (round(12 * math.cos(phase)), round(12 * math.sin(phase)))
    scene = table.copy()
    for layer, offset in ((shadow, (30, 40)), (book, (0, 0))):
        size = (round(layer.width * scale), round(layer.height * scale))
        turned = layer.resize(size, Image.LANCZOS)
        turned = turned.rotate(angle, Image.BICUBIC, expand=True)
        if layer is shadow:
            turned = turned.filter(ImageFilter.GaussianBlur(28))
        left = (SCENE_SIZE[0] - turned.width) // 2 + offset[0] + drift[0]
        top = BOOK_CENTER - turned.height // 2 + offset[1] + drift[1]
        scene.alpha_composite(turned, (left, top))
    width, height = SCENE_SIZE
    camera = Image.new("RGB", (width * 16 // 9, height * 16 // 9 // 2 * 2), "#9A6B45")
    camera.paste(scene.convert("RGB"), (0, (camera.height - height) // 2))
    return camera


def scene(cover):
    path = CACHE / "scenes" / f"{cover}.mp4"
    if path.exists():
        return path
    frames = CACHE / "frames" / str(cover)
    shutil.rmtree(frames, ignore_errors=True)
    frames.mkdir(parents=True)
    table, book = wood().convert("RGBA"), volume(cover)
    shadow = shadow_of(book)
    for step in range(VIDEO_FRAMES):
        frame = scene_frame(table, book, shadow, step)
        frame.save(frames / f"{step:03d}.jpg", quality=92)
    path.parent.mkdir(exist_ok=True)
    subprocess.run(["ffmpeg", "-y", "-loglevel", "error", "-framerate", "10", "-i",
                    frames / "%03d.jpg", "-c:v", "libx264", "-pix_fmt", "yuv420p", path],
                   check=True)
    return path


def start_emulator():
    if adb("get-state", timeout=10).strip() != b"device":
        port = SERIAL.removeprefix("emulator-")
        command = [EMULATOR / "emulator", "-avd", AVD, "-port", port, "-read-only",
                   "-no-snapshot", "-no-audio", "-no-window",
                   "-camera-back", f"videofile:{CAMERA}"]
        subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         start_new_session=True)
        adb("wait-for-device", timeout=300)
        while shell("getprop", "sys.boot_completed").strip() != "1":
            time.sleep(1)
        time.sleep(5)
    adb("root")
    adb("wait-for-device")
    adb("uninstall", PACKAGE)
    adb("install", APK, timeout=300)
    for scale in ("window_animation_scale", "transition_animation_scale",
                  "animator_duration_scale"):
        shell("settings", "put", "global", scale, "0")
    shell("settings", "put", "global", "hide_error_dialogs", "1")
    demo_mode()


def raw_folder(language, theme):
    return CACHE / "raw" / f"{language}-{theme}"


def capture_all(plan, found, packs):
    shutil.copy(scene(shelves(plan[0][0], found[plan[0][0]])["scan"][3]), CAMERA)
    start_emulator()
    try:
        for language, themes in plan:
            books = shelves(language, found[language])
            shutil.copy(scene(books["scan"][3]), CAMERA)
            chapters = found[language]["chapters"]
            for theme in themes:
                log(f"{language}: {theme}")
                seed(language, books, chapters, theme, packs)
                demo_mode()
                capture(language, books, raw_folder(language, theme))
    finally:
        shell("am", "force-stop", PACKAGE)
        shell(*DEMO, "exit")
        if WORKER:
            adb("emu", "kill")


def capture_parallel(plan, found, workers):
    for language, _ in plan:
        scene(shelves(language, found[language])["scan"][3])
    processes = []
    for index in range(workers):
        languages = [language for language, _ in plan[index::workers]]
        if not languages:
            continue
        serial = f"emulator-{5560 + 2 * index}"
        environment = os.environ | dict(SHELF_SERIAL=serial, SHELF_WORKER="1")
        command = [sys.executable, __file__, "--capture-only", "--locales", *languages]
        processes.append(subprocess.Popen(command, env=environment))
    failed = [process.args for process in processes if process.wait()]
    if failed:
        raise SystemExit(f"workers failed: {failed}")


def output_folder(language, theme):
    if theme == "Dark":
        return DARK
    return FASTLANE / LOCALES[language]["folder"] / "images/phoneScreenshots"


def without_band(screen, title_top):
    scale = screen.height / SCENE_SIZE[1]
    bottom_of_book = BOOK_CENTER + (BOOK_HEIGHT + PAGES) // 2
    start = round((bottom_of_book + BAND_MARGIN) * scale)
    empty = title_top - SHEET_MARGIN - start
    band = max(0, min(title_top - SHEET_TITLE_TARGET, empty))
    joined = Image.new(screen.mode, (screen.width, screen.height - band))
    joined.paste(screen.crop((0, 0, screen.width, start)))
    joined.paste(screen.crop((0, start + band, screen.width, screen.height)), (0, start))
    return joined


def compose_all(plan):
    for language, themes in plan:
        copy = LOCALES[language]["copy"]
        size = tiles.headline_size([headline for headline, _ in copy])
        for theme in themes:
            source, target = raw_folder(language, theme), output_folder(language, theme)
            target.mkdir(parents=True, exist_ok=True)
            for index, (name, (headline, detail)) in enumerate(zip(SCREENS, copy)):
                if not (source / f"{name}.png").exists():
                    continue
                screen = Image.open(source / f"{name}.png")
                if name == "8_scan":
                    title_top = int((source / "8_scan.txt").read_text())
                    screen = without_band(screen, title_top)
                dark = theme == "Dark"
                flipped = name in BOTTOM_HEAVY
                tile = tiles.compose(screen, index, headline, detail, size, dark, flipped)
                tile.save(target / f"{name}.jpg", quality=90, optimize=True)
            log(f"{language}: {theme} → {target.relative_to(ROOT)}")


def variants(languages, dark_only):
    if dark_only:
        return [("en", ["Dark"])]
    return [(language, ["Light", "Dark"] if language == "en" else ["Light"])
            for language in languages]


def main():
    parser = argparse.ArgumentParser(description="Capture and compose store screenshots")
    parser.add_argument("--locales", nargs="+", choices=LOCALES, default=list(LOCALES))
    parser.add_argument("--dark", action="store_true", help="only the dark English set")
    parser.add_argument("--compose-only", action="store_true",
                        help="reuse cached captures without the emulator")
    parser.add_argument("--capture-only", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--workers", type=int, default=1,
                        help="capture on this many emulators at once")
    arguments = parser.parse_args()
    plan = variants(arguments.locales, arguments.dark)
    if not arguments.compose_only:
        languages = [language for language, _ in plan]
        packs = catalogue_packs(languages)
        found = catalogue_books(languages, packs)
        if not arguments.capture_only:
            subprocess.run(["./gradlew", "-q", "assembleGithubDebug"], cwd=ROOT,
                           check=True)
        if arguments.workers > 1:
            capture_parallel(plan, found, arguments.workers)
        else:
            capture_all(plan, found, packs)
    if not arguments.capture_only:
        compose_all(plan)


if __name__ == "__main__":
    main()
