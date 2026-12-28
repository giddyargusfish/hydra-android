#!/usr/bin/env python3
"""Core UI translations for HydraNG, written fresh for this app (not taken
from the desktop's GPL locale files). One "|"-separated row per language, in
the order of KEYS. Writes android/tools/i18n/<locale>.json, merging with any
entries already there; then run android/tools/gen_strings.py.
"""
import json, os

KEYS = ("Add URL|Resume|Stop|Stop All|Delete|Delete Completed|Options|Scheduler|Start Queue|Stop Queue|Speed Limit|"
        "Categories|All Downloads|Compressed|Documents|Music|Programs|Video|AI & Datasets|Unfinished|Finished|Queues|"
        "General|Main download queue|Synchronization queue|File Name|Size|Status|Time left|Transfer rate|Last Try|"
        "Description|Complete|Queued|Stopped|Error|Waiting|Waiting for network|Add new download|Address (URL)|Save as|"
        "Category|Queue|Start Download|Download Later|Cancel|OK|Save|Apply|Close|Open|Open folder|Share|Redownload|"
        "Properties|Move to queue|Remove from queue|Download complete|Download failed|Pause All|Find|Theme|Language|"
        "Logs|About HydraNG|Check for updates|Tasks|Downloads|View|Help|Exit|Speed Limiter|Unlimited|"
        "Add batch download|Pause|Rename|Notifications|Sounds|Settings|Also delete the files|System default|Light|Dark").split("|")

ROWS = {
    "de": "URL hinzufügen|Fortsetzen|Stoppen|Alle stoppen|Löschen|Fertige löschen|Optionen|Zeitplaner|Warteschlange starten|Warteschlange stoppen|Geschwindigkeit|"
          "Kategorien|Alle Downloads|Archive|Dokumente|Musik|Programme|Video|KI & Datensätze|Unvollständig|Fertig|Warteschlangen|"
          "Allgemein|Haupt-Warteschlange|Synchronisations-Warteschlange|Dateiname|Größe|Status|Restzeit|Übertragungsrate|Letzter Versuch|"
          "Beschreibung|Fertig|In Warteschlange|Gestoppt|Fehler|Wartet|Warte auf Netzwerk|Neuer Download|Adresse (URL)|Speichern als|"
          "Kategorie|Warteschlange|Download starten|Später herunterladen|Abbrechen|OK|Speichern|Übernehmen|Schließen|Öffnen|Ordner öffnen|Teilen|Neu herunterladen|"
          "Eigenschaften|In Warteschlange verschieben|Aus Warteschlange entfernen|Download abgeschlossen|Download fehlgeschlagen|Alle pausieren|Suchen|Design|Sprache|"
          "Protokoll|Über HydraNG|Nach Updates suchen|Aufgaben|Downloads|Ansicht|Hilfe|Beenden|Geschwindigkeitsbegrenzung|Unbegrenzt|"
          "Stapel-Download hinzufügen|Pause|Umbenennen|Benachrichtigungen|Töne|Einstellungen|Dateien ebenfalls löschen|Systemstandard|Hell|Dunkel",
    "fr": "Ajouter une URL|Reprendre|Arrêter|Tout arrêter|Supprimer|Supprimer les terminés|Options|Planificateur|Démarrer la file|Arrêter la file|Vitesse|"
          "Catégories|Tous les téléchargements|Archives|Documents|Musique|Programmes|Vidéo|IA et jeux de données|Non terminés|Terminés|Files d'attente|"
          "Général|File principale|File de synchronisation|Nom du fichier|Taille|État|Temps restant|Débit|Dernier essai|"
          "Description|Terminé|En file|Arrêté|Erreur|En attente|En attente du réseau|Nouveau téléchargement|Adresse (URL)|Enregistrer sous|"
          "Catégorie|File|Démarrer le téléchargement|Télécharger plus tard|Annuler|OK|Enregistrer|Appliquer|Fermer|Ouvrir|Ouvrir le dossier|Partager|Retélécharger|"
          "Propriétés|Déplacer vers une file|Retirer de la file|Téléchargement terminé|Échec du téléchargement|Tout mettre en pause|Rechercher|Thème|Langue|"
          "Journaux|À propos de HydraNG|Rechercher des mises à jour|Tâches|Téléchargements|Affichage|Aide|Quitter|Limiteur de vitesse|Illimité|"
          "Ajouter un lot|Pause|Renommer|Notifications|Sons|Paramètres|Supprimer aussi les fichiers|Par défaut du système|Clair|Sombre",
    "es": "Añadir URL|Reanudar|Detener|Detener todo|Eliminar|Eliminar completados|Opciones|Programador|Iniciar cola|Detener cola|Velocidad|"
          "Categorías|Todas las descargas|Comprimidos|Documentos|Música|Programas|Vídeo|IA y conjuntos de datos|Sin terminar|Terminadas|Colas|"
          "General|Cola principal|Cola de sincronización|Nombre de archivo|Tamaño|Estado|Tiempo restante|Velocidad de transferencia|Último intento|"
          "Descripción|Completado|En cola|Detenido|Error|En espera|Esperando red|Nueva descarga|Dirección (URL)|Guardar como|"
          "Categoría|Cola|Iniciar descarga|Descargar más tarde|Cancelar|Aceptar|Guardar|Aplicar|Cerrar|Abrir|Abrir carpeta|Compartir|Volver a descargar|"
          "Propiedades|Mover a la cola|Quitar de la cola|Descarga completada|Descarga fallida|Pausar todo|Buscar|Tema|Idioma|"
          "Registros|Acerca de HydraNG|Buscar actualizaciones|Tareas|Descargas|Ver|Ayuda|Salir|Limitador de velocidad|Ilimitado|"
          "Añadir descarga por lotes|Pausar|Renombrar|Notificaciones|Sonidos|Ajustes|Eliminar también los archivos|Predeterminado del sistema|Claro|Oscuro",
    "it": "Aggiungi URL|Riprendi|Ferma|Ferma tutto|Elimina|Elimina completati|Opzioni|Pianificatore|Avvia coda|Ferma coda|Velocità|"
          "Categorie|Tutti i download|Archivi|Documenti|Musica|Programmi|Video|IA e dataset|Non completati|Completati|Code|"
          "Generale|Coda principale|Coda di sincronizzazione|Nome file|Dimensione|Stato|Tempo rimanente|Velocità di trasferimento|Ultimo tentativo|"
          "Descrizione|Completato|In coda|Fermato|Errore|In attesa|In attesa della rete|Nuovo download|Indirizzo (URL)|Salva come|"
          "Categoria|Coda|Avvia download|Scarica più tardi|Annulla|OK|Salva|Applica|Chiudi|Apri|Apri cartella|Condividi|Scarica di nuovo|"
          "Proprietà|Sposta in coda|Rimuovi dalla coda|Download completato|Download non riuscito|Metti tutto in pausa|Cerca|Tema|Lingua|"
          "Log|Informazioni su HydraNG|Controlla aggiornamenti|Attività|Download|Visualizza|Aiuto|Esci|Limitatore di velocità|Illimitata|"
          "Aggiungi download multiplo|Pausa|Rinomina|Notifiche|Suoni|Impostazioni|Elimina anche i file|Predefinito di sistema|Chiaro|Scuro",
    "pt": "Adicionar URL|Retomar|Parar|Parar tudo|Eliminar|Eliminar concluídos|Opções|Agendador|Iniciar fila|Parar fila|Velocidade|"
          "Categorias|Todas as transferências|Comprimidos|Documentos|Música|Programas|Vídeo|IA e conjuntos de dados|Por concluir|Concluídas|Filas|"
          "Geral|Fila principal|Fila de sincronização|Nome do ficheiro|Tamanho|Estado|Tempo restante|Taxa de transferência|Última tentativa|"
          "Descrição|Concluído|Na fila|Parado|Erro|A aguardar|A aguardar rede|Nova transferência|Endereço (URL)|Guardar como|"
          "Categoria|Fila|Iniciar transferência|Transferir mais tarde|Cancelar|OK|Guardar|Aplicar|Fechar|Abrir|Abrir pasta|Partilhar|Transferir novamente|"
          "Propriedades|Mover para fila|Remover da fila|Transferência concluída|Transferência falhou|Pausar tudo|Procurar|Tema|Idioma|"
          "Registos|Acerca do HydraNG|Procurar atualizações|Tarefas|Transferências|Ver|Ajuda|Sair|Limitador de velocidade|Ilimitado|"
          "Adicionar transferência em lote|Pausar|Mudar o nome|Notificações|Sons|Definições|Eliminar também os ficheiros|Predefinição do sistema|Claro|Escuro",
    "pt-BR": "Adicionar URL|Retomar|Parar|Parar tudo|Excluir|Excluir concluídos|Opções|Agendador|Iniciar fila|Parar fila|Velocidade|"
             "Categorias|Todos os downloads|Compactados|Documentos|Música|Programas|Vídeo|IA e conjuntos de dados|Não concluídos|Concluídos|Filas|"
             "Geral|Fila principal|Fila de sincronização|Nome do arquivo|Tamanho|Status|Tempo restante|Taxa de transferência|Última tentativa|"
             "Descrição|Concluído|Na fila|Parado|Erro|Aguardando|Aguardando rede|Novo download|Endereço (URL)|Salvar como|"
             "Categoria|Fila|Iniciar download|Baixar depois|Cancelar|OK|Salvar|Aplicar|Fechar|Abrir|Abrir pasta|Compartilhar|Baixar novamente|"
             "Propriedades|Mover para fila|Remover da fila|Download concluído|Falha no download|Pausar tudo|Buscar|Tema|Idioma|"
             "Logs|Sobre o HydraNG|Verificar atualizações|Tarefas|Downloads|Exibir|Ajuda|Sair|Limitador de velocidade|Ilimitado|"
             "Adicionar download em lote|Pausar|Renomear|Notificações|Sons|Configurações|Excluir também os arquivos|Padrão do sistema|Claro|Escuro",
    "nl": "URL toevoegen|Hervatten|Stoppen|Alles stoppen|Verwijderen|Voltooide verwijderen|Opties|Planner|Wachtrij starten|Wachtrij stoppen|Snelheid|"
          "Categorieën|Alle downloads|Archieven|Documenten|Muziek|Programma's|Video|AI & datasets|Onvoltooid|Voltooid|Wachtrijen|"
          "Algemeen|Hoofdwachtrij|Synchronisatiewachtrij|Bestandsnaam|Grootte|Status|Resterende tijd|Overdrachtssnelheid|Laatste poging|"
          "Beschrijving|Voltooid|In wachtrij|Gestopt|Fout|Wachten|Wachten op netwerk|Nieuwe download|Adres (URL)|Opslaan als|"
          "Categorie|Wachtrij|Download starten|Later downloaden|Annuleren|OK|Opslaan|Toepassen|Sluiten|Openen|Map openen|Delen|Opnieuw downloaden|"
          "Eigenschappen|Naar wachtrij verplaatsen|Uit wachtrij verwijderen|Download voltooid|Download mislukt|Alles pauzeren|Zoeken|Thema|Taal|"
          "Logboek|Over HydraNG|Controleren op updates|Taken|Downloads|Beeld|Help|Afsluiten|Snelheidsbegrenzer|Onbeperkt|"
          "Batchdownload toevoegen|Pauzeren|Hernoemen|Meldingen|Geluiden|Instellingen|Ook de bestanden verwijderen|Systeemstandaard|Licht|Donker",
    "sv": "Lägg till URL|Återuppta|Stoppa|Stoppa alla|Ta bort|Ta bort slutförda|Alternativ|Schemaläggare|Starta kö|Stoppa kö|Hastighet|"
          "Kategorier|Alla nedladdningar|Komprimerade|Dokument|Musik|Program|Video|AI och dataset|Ofärdiga|Färdiga|Köer|"
          "Allmänt|Huvudkö|Synkroniseringskö|Filnamn|Storlek|Status|Tid kvar|Överföringshastighet|Senaste försök|"
          "Beskrivning|Klar|I kö|Stoppad|Fel|Väntar|Väntar på nätverk|Ny nedladdning|Adress (URL)|Spara som|"
          "Kategori|Kö|Starta nedladdning|Ladda ned senare|Avbryt|OK|Spara|Verkställ|Stäng|Öppna|Öppna mapp|Dela|Ladda ned igen|"
          "Egenskaper|Flytta till kö|Ta bort från kö|Nedladdning klar|Nedladdningen misslyckades|Pausa alla|Sök|Tema|Språk|"
          "Loggar|Om HydraNG|Sök efter uppdateringar|Uppgifter|Nedladdningar|Visa|Hjälp|Avsluta|Hastighetsbegränsning|Obegränsad|"
          "Lägg till flera nedladdningar|Pausa|Byt namn|Aviseringar|Ljud|Inställningar|Ta även bort filerna|Systemstandard|Ljust|Mörkt",
    "da": "Tilføj URL|Genoptag|Stop|Stop alle|Slet|Slet fuldførte|Indstillinger|Planlægger|Start kø|Stop kø|Hastighed|"
          "Kategorier|Alle downloads|Komprimerede|Dokumenter|Musik|Programmer|Video|AI og datasæt|Ufærdige|Færdige|Køer|"
          "Generelt|Hovedkø|Synkroniseringskø|Filnavn|Størrelse|Status|Tid tilbage|Overførselshastighed|Sidste forsøg|"
          "Beskrivelse|Færdig|I kø|Stoppet|Fejl|Venter|Venter på netværk|Ny download|Adresse (URL)|Gem som|"
          "Kategori|Kø|Start download|Download senere|Annuller|OK|Gem|Anvend|Luk|Åbn|Åbn mappe|Del|Download igen|"
          "Egenskaber|Flyt til kø|Fjern fra kø|Download fuldført|Download mislykkedes|Sæt alle på pause|Søg|Tema|Sprog|"
          "Logfiler|Om HydraNG|Søg efter opdateringer|Opgaver|Downloads|Vis|Hjælp|Afslut|Hastighedsbegrænser|Ubegrænset|"
          "Tilføj flere downloads|Pause|Omdøb|Notifikationer|Lyde|Indstillinger|Slet også filerne|Systemstandard|Lys|Mørk",
    "fi": "Lisää URL|Jatka|Pysäytä|Pysäytä kaikki|Poista|Poista valmiit|Asetukset|Ajastin|Käynnistä jono|Pysäytä jono|Nopeus|"
          "Luokat|Kaikki lataukset|Pakatut|Asiakirjat|Musiikki|Ohjelmat|Video|Tekoäly ja aineistot|Keskeneräiset|Valmiit|Jonot|"
          "Yleinen|Päälatausjono|Synkronointijono|Tiedostonimi|Koko|Tila|Aikaa jäljellä|Siirtonopeus|Viimeisin yritys|"
          "Kuvaus|Valmis|Jonossa|Pysäytetty|Virhe|Odottaa|Odottaa verkkoa|Uusi lataus|Osoite (URL)|Tallenna nimellä|"
          "Luokka|Jono|Aloita lataus|Lataa myöhemmin|Peruuta|OK|Tallenna|Käytä|Sulje|Avaa|Avaa kansio|Jaa|Lataa uudelleen|"
          "Ominaisuudet|Siirrä jonoon|Poista jonosta|Lataus valmis|Lataus epäonnistui|Keskeytä kaikki|Etsi|Teema|Kieli|"
          "Lokit|Tietoja HydraNG:stä|Tarkista päivitykset|Tehtävät|Lataukset|Näytä|Ohje|Lopeta|Nopeusrajoitin|Rajoittamaton|"
          "Lisää useita latauksia|Keskeytä|Nimeä uudelleen|Ilmoitukset|Äänet|Asetukset|Poista myös tiedostot|Järjestelmän oletus|Vaalea|Tumma",
    "pl": "Dodaj URL|Wznów|Zatrzymaj|Zatrzymaj wszystko|Usuń|Usuń ukończone|Opcje|Harmonogram|Uruchom kolejkę|Zatrzymaj kolejkę|Prędkość|"
          "Kategorie|Wszystkie pobrania|Archiwa|Dokumenty|Muzyka|Programy|Wideo|AI i zbiory danych|Nieukończone|Ukończone|Kolejki|"
          "Ogólne|Kolejka główna|Kolejka synchronizacji|Nazwa pliku|Rozmiar|Stan|Pozostały czas|Prędkość transferu|Ostatnia próba|"
          "Opis|Ukończono|W kolejce|Zatrzymano|Błąd|Oczekuje|Oczekiwanie na sieć|Nowe pobieranie|Adres (URL)|Zapisz jako|"
          "Kategoria|Kolejka|Rozpocznij pobieranie|Pobierz później|Anuluj|OK|Zapisz|Zastosuj|Zamknij|Otwórz|Otwórz folder|Udostępnij|Pobierz ponownie|"
          "Właściwości|Przenieś do kolejki|Usuń z kolejki|Pobieranie ukończone|Pobieranie nie powiodło się|Wstrzymaj wszystko|Znajdź|Motyw|Język|"
          "Dzienniki|O HydraNG|Sprawdź aktualizacje|Zadania|Pobrania|Widok|Pomoc|Zakończ|Ogranicznik prędkości|Bez limitu|"
          "Dodaj wiele pobrań|Wstrzymaj|Zmień nazwę|Powiadomienia|Dźwięki|Ustawienia|Usuń także pliki|Domyślny systemowy|Jasny|Ciemny",
    "cs": "Přidat URL|Pokračovat|Zastavit|Zastavit vše|Smazat|Smazat dokončené|Možnosti|Plánovač|Spustit frontu|Zastavit frontu|Rychlost|"
          "Kategorie|Všechna stahování|Archivy|Dokumenty|Hudba|Programy|Video|AI a datové sady|Nedokončené|Dokončené|Fronty|"
          "Obecné|Hlavní fronta|Synchronizační fronta|Název souboru|Velikost|Stav|Zbývající čas|Přenosová rychlost|Poslední pokus|"
          "Popis|Dokončeno|Ve frontě|Zastaveno|Chyba|Čeká|Čeká na síť|Nové stahování|Adresa (URL)|Uložit jako|"
          "Kategorie|Fronta|Zahájit stahování|Stáhnout později|Zrušit|OK|Uložit|Použít|Zavřít|Otevřít|Otevřít složku|Sdílet|Stáhnout znovu|"
          "Vlastnosti|Přesunout do fronty|Odebrat z fronty|Stahování dokončeno|Stahování selhalo|Pozastavit vše|Hledat|Motiv|Jazyk|"
          "Protokoly|O aplikaci HydraNG|Zkontrolovat aktualizace|Úlohy|Stahování|Zobrazit|Nápověda|Ukončit|Omezovač rychlosti|Neomezeno|"
          "Přidat hromadné stahování|Pozastavit|Přejmenovat|Oznámení|Zvuky|Nastavení|Smazat i soubory|Podle systému|Světlý|Tmavý",
    "hu": "URL hozzáadása|Folytatás|Leállítás|Összes leállítása|Törlés|Befejezettek törlése|Beállítások|Ütemező|Sor indítása|Sor leállítása|Sebesség|"
          "Kategóriák|Összes letöltés|Tömörített|Dokumentumok|Zene|Programok|Videó|MI és adatkészletek|Befejezetlen|Befejezett|Sorok|"
          "Általános|Fő letöltési sor|Szinkronizálási sor|Fájlnév|Méret|Állapot|Hátralévő idő|Átviteli sebesség|Utolsó próbálkozás|"
          "Leírás|Kész|Sorban|Leállítva|Hiba|Várakozik|Hálózatra vár|Új letöltés|Cím (URL)|Mentés másként|"
          "Kategória|Sor|Letöltés indítása|Letöltés később|Mégse|OK|Mentés|Alkalmaz|Bezárás|Megnyitás|Mappa megnyitása|Megosztás|Újraletöltés|"
          "Tulajdonságok|Áthelyezés sorba|Eltávolítás a sorból|A letöltés kész|A letöltés sikertelen|Összes szüneteltetése|Keresés|Téma|Nyelv|"
          "Naplók|A HydraNG névjegye|Frissítések keresése|Feladatok|Letöltések|Nézet|Súgó|Kilépés|Sebességkorlátozó|Korlátlan|"
          "Csoportos letöltés hozzáadása|Szünet|Átnevezés|Értesítések|Hangok|Beállítások|A fájlok törlése is|Rendszer alapértelmezése|Világos|Sötét",
    "ro": "Adaugă URL|Reia|Oprește|Oprește tot|Șterge|Șterge finalizatele|Opțiuni|Planificator|Pornește coada|Oprește coada|Viteză|"
          "Categorii|Toate descărcările|Arhive|Documente|Muzică|Programe|Video|AI și seturi de date|Nefinalizate|Finalizate|Cozi|"
          "General|Coada principală|Coada de sincronizare|Nume fișier|Dimensiune|Stare|Timp rămas|Rată de transfer|Ultima încercare|"
          "Descriere|Finalizat|În coadă|Oprit|Eroare|În așteptare|Se așteaptă rețeaua|Descărcare nouă|Adresă (URL)|Salvează ca|"
          "Categorie|Coadă|Pornește descărcarea|Descarcă mai târziu|Anulează|OK|Salvează|Aplică|Închide|Deschide|Deschide dosarul|Partajează|Descarcă din nou|"
          "Proprietăți|Mută în coadă|Elimină din coadă|Descărcare finalizată|Descărcare eșuată|Pauză la tot|Caută|Temă|Limbă|"
          "Jurnale|Despre HydraNG|Caută actualizări|Sarcini|Descărcări|Vizualizare|Ajutor|Ieșire|Limitator de viteză|Nelimitat|"
          "Adaugă descărcare în lot|Pauză|Redenumește|Notificări|Sunete|Setări|Șterge și fișierele|Implicit sistem|Luminos|Întunecat",
    "el": "Προσθήκη URL|Συνέχεια|Διακοπή|Διακοπή όλων|Διαγραφή|Διαγραφή ολοκληρωμένων|Επιλογές|Χρονοπρογραμματιστής|Έναρξη ουράς|Διακοπή ουράς|Ταχύτητα|"
          "Κατηγορίες|Όλες οι λήψεις|Συμπιεσμένα|Έγγραφα|Μουσική|Προγράμματα|Βίντεο|ΤΝ και σύνολα δεδομένων|Μη ολοκληρωμένες|Ολοκληρωμένες|Ουρές|"
          "Γενικά|Κύρια ουρά λήψεων|Ουρά συγχρονισμού|Όνομα αρχείου|Μέγεθος|Κατάσταση|Υπολειπόμενος χρόνος|Ρυθμός μεταφοράς|Τελευταία προσπάθεια|"
          "Περιγραφή|Ολοκληρώθηκε|Σε ουρά|Διακόπηκε|Σφάλμα|Σε αναμονή|Αναμονή για δίκτυο|Νέα λήψη|Διεύθυνση (URL)|Αποθήκευση ως|"
          "Κατηγορία|Ουρά|Έναρξη λήψης|Λήψη αργότερα|Ακύρωση|OK|Αποθήκευση|Εφαρμογή|Κλείσιμο|Άνοιγμα|Άνοιγμα φακέλου|Κοινοποίηση|Νέα λήψη ξανά|"
          "Ιδιότητες|Μετακίνηση σε ουρά|Αφαίρεση από ουρά|Η λήψη ολοκληρώθηκε|Η λήψη απέτυχε|Παύση όλων|Εύρεση|Θέμα|Γλώσσα|"
          "Αρχεία καταγραφής|Σχετικά με το HydraNG|Έλεγχος για ενημερώσεις|Εργασίες|Λήψεις|Προβολή|Βοήθεια|Έξοδος|Περιοριστής ταχύτητας|Απεριόριστη|"
          "Προσθήκη ομαδικής λήψης|Παύση|Μετονομασία|Ειδοποιήσεις|Ήχοι|Ρυθμίσεις|Διαγραφή και των αρχείων|Προεπιλογή συστήματος|Φωτεινό|Σκοτεινό",
    "ru": "Добавить URL|Возобновить|Остановить|Остановить все|Удалить|Удалить завершённые|Параметры|Планировщик|Запустить очередь|Остановить очередь|Скорость|"
          "Категории|Все загрузки|Архивы|Документы|Музыка|Программы|Видео|ИИ и датасеты|Незавершённые|Завершённые|Очереди|"
          "Общие|Основная очередь|Очередь синхронизации|Имя файла|Размер|Состояние|Осталось|Скорость передачи|Последняя попытка|"
          "Описание|Завершено|В очереди|Остановлено|Ошибка|Ожидание|Ожидание сети|Новая загрузка|Адрес (URL)|Сохранить как|"
          "Категория|Очередь|Начать загрузку|Загрузить позже|Отмена|ОК|Сохранить|Применить|Закрыть|Открыть|Открыть папку|Поделиться|Загрузить заново|"
          "Свойства|Переместить в очередь|Убрать из очереди|Загрузка завершена|Ошибка загрузки|Приостановить все|Найти|Тема|Язык|"
          "Журнал|О HydraNG|Проверить обновления|Задачи|Загрузки|Вид|Справка|Выход|Ограничение скорости|Без ограничений|"
          "Добавить пакетную загрузку|Пауза|Переименовать|Уведомления|Звуки|Настройки|Удалить и файлы|Как в системе|Светлая|Тёмная",
    "uk": "Додати URL|Відновити|Зупинити|Зупинити все|Видалити|Видалити завершені|Параметри|Планувальник|Запустити чергу|Зупинити чергу|Швидкість|"
          "Категорії|Усі завантаження|Архіви|Документи|Музика|Програми|Відео|ШІ та набори даних|Незавершені|Завершені|Черги|"
          "Загальні|Основна черга|Черга синхронізації|Ім'я файлу|Розмір|Стан|Залишилось|Швидкість передачі|Остання спроба|"
          "Опис|Завершено|У черзі|Зупинено|Помилка|Очікування|Очікування мережі|Нове завантаження|Адреса (URL)|Зберегти як|"
          "Категорія|Черга|Почати завантаження|Завантажити пізніше|Скасувати|OK|Зберегти|Застосувати|Закрити|Відкрити|Відкрити теку|Поділитися|Завантажити знову|"
          "Властивості|Перемістити до черги|Прибрати з черги|Завантаження завершено|Помилка завантаження|Призупинити все|Знайти|Тема|Мова|"
          "Журнал|Про HydraNG|Перевірити оновлення|Завдання|Завантаження|Вигляд|Довідка|Вихід|Обмеження швидкості|Без обмежень|"
          "Додати пакетне завантаження|Пауза|Перейменувати|Сповіщення|Звуки|Налаштування|Видалити й файли|Як у системі|Світла|Темна",
    "tr": "URL ekle|Devam et|Durdur|Tümünü durdur|Sil|Tamamlananları sil|Seçenekler|Zamanlayıcı|Kuyruğu başlat|Kuyruğu durdur|Hız|"
          "Kategoriler|Tüm indirmeler|Sıkıştırılmış|Belgeler|Müzik|Programlar|Video|YZ ve veri kümeleri|Bitmemiş|Bitmiş|Kuyruklar|"
          "Genel|Ana indirme kuyruğu|Eşitleme kuyruğu|Dosya adı|Boyut|Durum|Kalan süre|Aktarım hızı|Son deneme|"
          "Açıklama|Tamamlandı|Kuyrukta|Durduruldu|Hata|Bekliyor|Ağ bekleniyor|Yeni indirme|Adres (URL)|Farklı kaydet|"
          "Kategori|Kuyruk|İndirmeyi başlat|Sonra indir|İptal|Tamam|Kaydet|Uygula|Kapat|Aç|Klasörü aç|Paylaş|Yeniden indir|"
          "Özellikler|Kuyruğa taşı|Kuyruktan çıkar|İndirme tamamlandı|İndirme başarısız|Tümünü duraklat|Bul|Tema|Dil|"
          "Günlükler|HydraNG hakkında|Güncellemeleri denetle|Görevler|İndirmeler|Görünüm|Yardım|Çıkış|Hız sınırlayıcı|Sınırsız|"
          "Toplu indirme ekle|Duraklat|Yeniden adlandır|Bildirimler|Sesler|Ayarlar|Dosyaları da sil|Sistem varsayılanı|Açık|Koyu",
    "ar": "إضافة رابط|استئناف|إيقاف|إيقاف الكل|حذف|حذف المكتملة|الخيارات|المجدول|بدء قائمة الانتظار|إيقاف قائمة الانتظار|السرعة|"
          "الفئات|كل التنزيلات|مضغوطة|مستندات|موسيقى|برامج|فيديو|ذكاء اصطناعي وبيانات|غير مكتملة|مكتملة|قوائم الانتظار|"
          "عام|قائمة التنزيل الرئيسية|قائمة المزامنة|اسم الملف|الحجم|الحالة|الوقت المتبقي|معدل النقل|آخر محاولة|"
          "الوصف|مكتمل|في قائمة الانتظار|متوقف|خطأ|في الانتظار|في انتظار الشبكة|تنزيل جديد|العنوان (URL)|حفظ باسم|"
          "الفئة|قائمة الانتظار|بدء التنزيل|التنزيل لاحقًا|إلغاء|موافق|حفظ|تطبيق|إغلاق|فتح|فتح المجلد|مشاركة|إعادة التنزيل|"
          "الخصائص|نقل إلى قائمة انتظار|إزالة من قائمة الانتظار|اكتمل التنزيل|فشل التنزيل|إيقاف الكل مؤقتًا|بحث|السمة|اللغة|"
          "السجلات|حول HydraNG|التحقق من التحديثات|المهام|التنزيلات|عرض|مساعدة|خروج|محدد السرعة|غير محدود|"
          "إضافة تنزيل دفعي|إيقاف مؤقت|إعادة تسمية|الإشعارات|الأصوات|الإعدادات|حذف الملفات أيضًا|افتراضي النظام|فاتح|داكن",
    "fa": "افزودن نشانی|ادامه|توقف|توقف همه|حذف|حذف تکمیل‌شده‌ها|گزینه‌ها|زمان‌بند|شروع صف|توقف صف|سرعت|"
          "دسته‌ها|همه بارگیری‌ها|فشرده|اسناد|موسیقی|برنامه‌ها|ویدیو|هوش مصنوعی و داده‌ها|ناتمام|تمام‌شده|صف‌ها|"
          "عمومی|صف اصلی بارگیری|صف همگام‌سازی|نام پرونده|اندازه|وضعیت|زمان باقی‌مانده|سرعت انتقال|آخرین تلاش|"
          "توضیحات|تکمیل شد|در صف|متوقف شد|خطا|در انتظار|در انتظار شبکه|بارگیری جدید|نشانی (URL)|ذخیره با نام|"
          "دسته|صف|شروع بارگیری|بارگیری بعداً|لغو|تأیید|ذخیره|اعمال|بستن|باز کردن|باز کردن پوشه|هم‌رسانی|بارگیری دوباره|"
          "ویژگی‌ها|انتقال به صف|حذف از صف|بارگیری تکمیل شد|بارگیری ناموفق بود|مکث همه|جستجو|پوسته|زبان|"
          "گزارش‌ها|درباره HydraNG|بررسی به‌روزرسانی|کارها|بارگیری‌ها|نما|راهنما|خروج|محدودکننده سرعت|نامحدود|"
          "افزودن بارگیری گروهی|مکث|تغییر نام|اعلان‌ها|صداها|تنظیمات|پرونده‌ها هم حذف شوند|پیش‌فرض سیستم|روشن|تیره",
    "he": "הוספת כתובת|המשך|עצירה|עצירת הכול|מחיקה|מחיקת שהושלמו|אפשרויות|מתזמן|הפעלת תור|עצירת תור|מהירות|"
          "קטגוריות|כל ההורדות|דחוסים|מסמכים|מוזיקה|תוכנות|וידאו|בינה מלאכותית ונתונים|לא הושלמו|הושלמו|תורים|"
          "כללי|תור ההורדות הראשי|תור סנכרון|שם קובץ|גודל|מצב|זמן שנותר|קצב העברה|ניסיון אחרון|"
          "תיאור|הושלם|בתור|נעצר|שגיאה|ממתין|ממתין לרשת|הורדה חדשה|כתובת (URL)|שמירה בשם|"
          "קטגוריה|תור|התחלת הורדה|הורדה מאוחר יותר|ביטול|אישור|שמירה|החלה|סגירה|פתיחה|פתיחת תיקייה|שיתוף|הורדה מחדש|"
          "מאפיינים|העברה לתור|הסרה מהתור|ההורדה הושלמה|ההורדה נכשלה|השהיית הכול|חיפוש|ערכת נושא|שפה|"
          "יומנים|אודות HydraNG|בדיקת עדכונים|משימות|הורדות|תצוגה|עזרה|יציאה|מגביל מהירות|ללא הגבלה|"
          "הוספת הורדה מרובה|השהיה|שינוי שם|התראות|צלילים|הגדרות|למחוק גם את הקבצים|ברירת המחדל של המערכת|בהיר|כהה",
    "hi": "URL जोड़ें|फिर शुरू करें|रोकें|सभी रोकें|हटाएँ|पूर्ण हटाएँ|विकल्प|शेड्यूलर|कतार शुरू करें|कतार रोकें|गति|"
          "श्रेणियाँ|सभी डाउनलोड|संपीड़ित|दस्तावेज़|संगीत|प्रोग्राम|वीडियो|AI और डेटासेट|अधूरे|पूर्ण|कतारें|"
          "सामान्य|मुख्य डाउनलोड कतार|सिंक्रोनाइज़ेशन कतार|फ़ाइल नाम|आकार|स्थिति|शेष समय|स्थानांतरण दर|अंतिम प्रयास|"
          "विवरण|पूर्ण|कतार में|रुका हुआ|त्रुटि|प्रतीक्षा में|नेटवर्क की प्रतीक्षा|नया डाउनलोड|पता (URL)|इस रूप में सहेजें|"
          "श्रेणी|कतार|डाउनलोड शुरू करें|बाद में डाउनलोड करें|रद्द करें|ठीक है|सहेजें|लागू करें|बंद करें|खोलें|फ़ोल्डर खोलें|साझा करें|फिर से डाउनलोड करें|"
          "गुण|कतार में ले जाएँ|कतार से हटाएँ|डाउनलोड पूर्ण|डाउनलोड विफल|सभी रोकें (विराम)|खोजें|थीम|भाषा|"
          "लॉग|HydraNG के बारे में|अपडेट जाँचें|कार्य|डाउनलोड|देखें|सहायता|बाहर निकलें|गति सीमक|असीमित|"
          "बैच डाउनलोड जोड़ें|विराम|नाम बदलें|सूचनाएँ|ध्वनियाँ|सेटिंग्स|फ़ाइलें भी हटाएँ|सिस्टम डिफ़ॉल्ट|हल्का|गहरा",
    "id": "Tambah URL|Lanjutkan|Hentikan|Hentikan semua|Hapus|Hapus yang selesai|Opsi|Penjadwal|Mulai antrean|Hentikan antrean|Kecepatan|"
          "Kategori|Semua unduhan|Terkompresi|Dokumen|Musik|Program|Video|AI & dataset|Belum selesai|Selesai|Antrean|"
          "Umum|Antrean unduhan utama|Antrean sinkronisasi|Nama file|Ukuran|Status|Sisa waktu|Laju transfer|Percobaan terakhir|"
          "Deskripsi|Selesai|Dalam antrean|Dihentikan|Galat|Menunggu|Menunggu jaringan|Unduhan baru|Alamat (URL)|Simpan sebagai|"
          "Kategori|Antrean|Mulai unduh|Unduh nanti|Batal|OK|Simpan|Terapkan|Tutup|Buka|Buka folder|Bagikan|Unduh ulang|"
          "Properti|Pindahkan ke antrean|Keluarkan dari antrean|Unduhan selesai|Unduhan gagal|Jeda semua|Cari|Tema|Bahasa|"
          "Log|Tentang HydraNG|Periksa pembaruan|Tugas|Unduhan|Tampilan|Bantuan|Keluar|Pembatas kecepatan|Tanpa batas|"
          "Tambah unduhan massal|Jeda|Ganti nama|Notifikasi|Suara|Setelan|Hapus juga filenya|Bawaan sistem|Terang|Gelap",
    "vi": "Thêm URL|Tiếp tục|Dừng|Dừng tất cả|Xóa|Xóa mục đã xong|Tùy chọn|Lập lịch|Bắt đầu hàng đợi|Dừng hàng đợi|Tốc độ|"
          "Danh mục|Tất cả tải xuống|Tệp nén|Tài liệu|Nhạc|Chương trình|Video|AI và bộ dữ liệu|Chưa xong|Đã xong|Hàng đợi|"
          "Chung|Hàng đợi tải chính|Hàng đợi đồng bộ|Tên tệp|Kích thước|Trạng thái|Thời gian còn lại|Tốc độ truyền|Lần thử cuối|"
          "Mô tả|Hoàn tất|Trong hàng đợi|Đã dừng|Lỗi|Đang chờ|Đang chờ mạng|Tải xuống mới|Địa chỉ (URL)|Lưu thành|"
          "Danh mục|Hàng đợi|Bắt đầu tải|Tải sau|Hủy|OK|Lưu|Áp dụng|Đóng|Mở|Mở thư mục|Chia sẻ|Tải lại|"
          "Thuộc tính|Chuyển vào hàng đợi|Bỏ khỏi hàng đợi|Đã tải xong|Tải xuống thất bại|Tạm dừng tất cả|Tìm|Giao diện|Ngôn ngữ|"
          "Nhật ký|Giới thiệu HydraNG|Kiểm tra cập nhật|Tác vụ|Tải xuống|Xem|Trợ giúp|Thoát|Giới hạn tốc độ|Không giới hạn|"
          "Thêm tải hàng loạt|Tạm dừng|Đổi tên|Thông báo|Âm thanh|Cài đặt|Xóa cả tệp|Mặc định hệ thống|Sáng|Tối",
    "th": "เพิ่ม URL|ดำเนินการต่อ|หยุด|หยุดทั้งหมด|ลบ|ลบที่เสร็จแล้ว|ตัวเลือก|ตัวตั้งเวลา|เริ่มคิว|หยุดคิว|ความเร็ว|"
          "หมวดหมู่|การดาวน์โหลดทั้งหมด|ไฟล์บีบอัด|เอกสาร|เพลง|โปรแกรม|วิดีโอ|AI และชุดข้อมูล|ยังไม่เสร็จ|เสร็จแล้ว|คิว|"
          "ทั่วไป|คิวดาวน์โหลดหลัก|คิวซิงค์|ชื่อไฟล์|ขนาด|สถานะ|เวลาที่เหลือ|อัตราการถ่ายโอน|ลองครั้งล่าสุด|"
          "คำอธิบาย|เสร็จสมบูรณ์|อยู่ในคิว|หยุดแล้ว|ข้อผิดพลาด|กำลังรอ|กำลังรอเครือข่าย|ดาวน์โหลดใหม่|ที่อยู่ (URL)|บันทึกเป็น|"
          "หมวดหมู่|คิว|เริ่มดาวน์โหลด|ดาวน์โหลดภายหลัง|ยกเลิก|ตกลง|บันทึก|ใช้|ปิด|เปิด|เปิดโฟลเดอร์|แชร์|ดาวน์โหลดใหม่อีกครั้ง|"
          "คุณสมบัติ|ย้ายไปยังคิว|นำออกจากคิว|ดาวน์โหลดเสร็จแล้ว|ดาวน์โหลดล้มเหลว|หยุดชั่วคราวทั้งหมด|ค้นหา|ธีม|ภาษา|"
          "บันทึกการทำงาน|เกี่ยวกับ HydraNG|ตรวจหาอัปเดต|งาน|การดาวน์โหลด|มุมมอง|ความช่วยเหลือ|ออก|ตัวจำกัดความเร็ว|ไม่จำกัด|"
          "เพิ่มการดาวน์โหลดแบบกลุ่ม|หยุดชั่วคราว|เปลี่ยนชื่อ|การแจ้งเตือน|เสียง|การตั้งค่า|ลบไฟล์ด้วย|ค่าเริ่มต้นของระบบ|สว่าง|มืด",
    "ja": "URLを追加|再開|停止|すべて停止|削除|完了済みを削除|オプション|スケジューラ|キューを開始|キューを停止|速度制限|"
          "カテゴリ|すべてのダウンロード|圧縮ファイル|ドキュメント|音楽|プログラム|動画|AI・データセット|未完了|完了|キュー|"
          "一般|メインキュー|同期キュー|ファイル名|サイズ|状態|残り時間|転送速度|最終試行|"
          "説明|完了|待機中|停止|エラー|待機中|ネットワーク待ち|新規ダウンロード|アドレス (URL)|名前を付けて保存|"
          "カテゴリ|キュー|ダウンロード開始|後でダウンロード|キャンセル|OK|保存|適用|閉じる|開く|フォルダを開く|共有|再ダウンロード|"
          "プロパティ|キューへ移動|キューから削除|ダウンロード完了|ダウンロード失敗|すべて一時停止|検索|テーマ|言語|"
          "ログ|HydraNGについて|アップデートを確認|タスク|ダウンロード|表示|ヘルプ|終了|速度制限|無制限|"
          "一括ダウンロードを追加|一時停止|名前を変更|通知|サウンド|設定|ファイルも削除|システムのデフォルト|ライト|ダーク",
    "ko": "URL 추가|재개|중지|모두 중지|삭제|완료 항목 삭제|옵션|예약|대기열 시작|대기열 중지|속도 제한|"
          "카테고리|모든 다운로드|압축 파일|문서|음악|프로그램|동영상|AI 및 데이터셋|미완료|완료|대기열|"
          "일반|기본 다운로드 대기열|동기화 대기열|파일 이름|크기|상태|남은 시간|전송 속도|마지막 시도|"
          "설명|완료|대기 중|중지됨|오류|대기 중|네트워크 대기 중|새 다운로드|주소 (URL)|다른 이름으로 저장|"
          "카테고리|대기열|다운로드 시작|나중에 다운로드|취소|확인|저장|적용|닫기|열기|폴더 열기|공유|다시 다운로드|"
          "속성|대기열로 이동|대기열에서 제거|다운로드 완료|다운로드 실패|모두 일시정지|찾기|테마|언어|"
          "로그|HydraNG 정보|업데이트 확인|작업|다운로드|보기|도움말|종료|속도 제한기|무제한|"
          "일괄 다운로드 추가|일시정지|이름 바꾸기|알림|소리|설정|파일도 삭제|시스템 기본값|밝게|어둡게",
    "zh": "添加网址|继续|停止|全部停止|删除|删除已完成|选项|计划任务|开始队列|停止队列|限速|"
          "分类|全部下载|压缩文件|文档|音乐|程序|视频|AI 与数据集|未完成|已完成|队列|"
          "常规|主下载队列|同步队列|文件名|大小|状态|剩余时间|传输速率|上次尝试|"
          "描述|已完成|排队中|已停止|错误|等待中|等待网络|新建下载|地址 (URL)|另存为|"
          "分类|队列|开始下载|稍后下载|取消|确定|保存|应用|关闭|打开|打开文件夹|分享|重新下载|"
          "属性|移到队列|从队列移除|下载完成|下载失败|全部暂停|查找|主题|语言|"
          "日志|关于 HydraNG|检查更新|任务|下载|视图|帮助|退出|速度限制器|不限速|"
          "添加批量下载|暂停|重命名|通知|声音|设置|同时删除文件|跟随系统|浅色|深色",
    "zh-hant": "新增網址|繼續|停止|全部停止|刪除|刪除已完成|選項|排程器|開始佇列|停止佇列|限速|"
               "分類|全部下載|壓縮檔|文件|音樂|程式|影片|AI 與資料集|未完成|已完成|佇列|"
               "一般|主下載佇列|同步佇列|檔案名稱|大小|狀態|剩餘時間|傳輸速率|上次嘗試|"
               "說明|已完成|佇列中|已停止|錯誤|等待中|等待網路|新增下載|位址 (URL)|另存為|"
               "分類|佇列|開始下載|稍後下載|取消|確定|儲存|套用|關閉|開啟|開啟資料夾|分享|重新下載|"
               "內容|移至佇列|從佇列移除|下載完成|下載失敗|全部暫停|尋找|主題|語言|"
               "記錄|關於 HydraNG|檢查更新|工作|下載|檢視|說明|結束|速度限制器|不限速|"
               "新增批次下載|暫停|重新命名|通知|音效|設定|同時刪除檔案|跟隨系統|淺色|深色",
}

# Extra keys that share a translation with a core key.
ALIASES = {"Last try": "Last Try", "Completed": "Complete"}

def main():
    here = os.path.dirname(os.path.abspath(__file__))
    for loc, row in ROWS.items():
        vals = row.split("|")
        assert len(vals) == len(KEYS), (loc, len(vals), len(KEYS))
        m = dict(zip(KEYS, vals))
        for a, k in ALIASES.items():
            m.setdefault(a, m[k])
        path = os.path.join(here, loc + ".json")
        old = json.load(open(path, encoding="utf-8")) if os.path.exists(path) else {}
        old.update(m)
        json.dump(old, open(path, "w", encoding="utf-8"), ensure_ascii=False, indent=1, sort_keys=True)
    print("wrote", len(ROWS), "locales x", len(KEYS), "strings")

main()
