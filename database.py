#!/usr/bin/env python3
"""
Database module untuk LazyFramework C2 Server
Dengan WAL mode, timeout, dan retry mechanism
"""

import sqlite3
import json
import datetime
import time
import threading
import os
from contextlib import contextmanager

# ==================== DATABASE CONFIG ====================
DATABASE = 'c2.db'
DB_TIMEOUT = 30
DB_RETRY_COUNT = 5
DB_RETRY_DELAY = 0.5

# ==================== THREAD LOCAL ====================
_thread_local = threading.local()

def get_connection():
    """Get database connection with WAL mode and timeout"""
    try:
        conn = sqlite3.connect(
            DATABASE,
            timeout=DB_TIMEOUT,
            check_same_thread=False,
            isolation_level=None
        )
        conn.row_factory = sqlite3.Row
        
        conn.execute('PRAGMA journal_mode=WAL')
        conn.execute('PRAGMA synchronous=NORMAL')
        conn.execute('PRAGMA cache_size=10000')
        conn.execute('PRAGMA busy_timeout=30000')
        
        return conn
    except sqlite3.OperationalError as e:
        if 'database is locked' in str(e):
            time.sleep(1)
            return get_connection()
        raise e

@contextmanager
def db_connection():
    """Context manager for database connection with retry"""
    max_retries = DB_RETRY_COUNT
    for attempt in range(max_retries):
        try:
            conn = get_connection()
            yield conn
            conn.close()
            return
        except sqlite3.OperationalError as e:
            if 'database is locked' in str(e) and attempt < max_retries - 1:
                wait_time = DB_RETRY_DELAY * (attempt + 1)
                print(f"⚠️ Database locked, retrying in {wait_time}s... (attempt {attempt+1}/{max_retries})")
                time.sleep(wait_time)
                continue
            raise e
        except Exception as e:
            print(f"❌ Database error: {e}")
            raise e

def execute_with_retry(func, *args, **kwargs):
    """Execute function with automatic retry on lock"""
    max_retries = DB_RETRY_COUNT
    last_error = None
    
    for attempt in range(max_retries):
        try:
            return func(*args, **kwargs)
        except sqlite3.OperationalError as e:
            if 'database is locked' in str(e) and attempt < max_retries - 1:
                wait_time = DB_RETRY_DELAY * (attempt + 1)
                print(f"⚠️ Database locked, retrying operation... (attempt {attempt+1}/{max_retries})")
                time.sleep(wait_time)
                last_error = e
                continue
            raise e
        except Exception as e:
            raise e
    
    if last_error:
        raise last_error
    return None

# ==================== INIT DATABASE ====================

def init_db():
    """Initialize database with WAL mode"""
    try:
        with db_connection() as conn:
            cursor = conn.cursor()
            
            cursor.execute('PRAGMA journal_mode=WAL')
            cursor.execute('PRAGMA synchronous=NORMAL')
            
            cursor.execute('''
                CREATE TABLE IF NOT EXISTS agents (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    agent_id TEXT UNIQUE NOT NULL,
                    device TEXT,
                    android_version TEXT,
                    manufacturer TEXT,
                    last_seen TIMESTAMP,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
            ''')
            
            cursor.execute('''
                CREATE TABLE IF NOT EXISTS commands (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    agent_id TEXT NOT NULL,
                    command TEXT NOT NULL,
                    status TEXT DEFAULT 'pending',
                    sent_at TIMESTAMP,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (agent_id) REFERENCES agents(agent_id)
                )
            ''')
            
            cursor.execute('''
                CREATE TABLE IF NOT EXISTS results (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    agent_id TEXT NOT NULL,
                    command_id INTEGER,
                    command TEXT NOT NULL,
                    result TEXT,
                    result_size INTEGER,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                    FOREIGN KEY (agent_id) REFERENCES agents(agent_id),
                    FOREIGN KEY (command_id) REFERENCES commands(id)
                )
            ''')
            
            cursor.execute('''
                CREATE TABLE IF NOT EXISTS logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    agent_id TEXT,
                    level TEXT,
                    message TEXT,
                    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
                )
            ''')
            
            cursor.execute('CREATE INDEX IF NOT EXISTS idx_agents_agent_id ON agents(agent_id)')
            cursor.execute('CREATE INDEX IF NOT EXISTS idx_commands_agent_id ON commands(agent_id)')
            cursor.execute('CREATE INDEX IF NOT EXISTS idx_commands_status ON commands(status)')
            cursor.execute('CREATE INDEX IF NOT EXISTS idx_results_agent_id ON results(agent_id)')
            cursor.execute('CREATE INDEX IF NOT EXISTS idx_results_created ON results(created_at)')
            cursor.execute('CREATE INDEX IF NOT EXISTS idx_logs_agent_id ON logs(agent_id)')
            
            conn.commit()
            print("✅ Database initialized successfully (WAL mode enabled)")
            
    except Exception as e:
        print(f"❌ Database init error: {e}")
        raise

# ==================== AGENT OPERATIONS ====================

def save_agent(agent_id, device=None, android_version=None, manufacturer=None, last_seen=None):
    """Save agent with retry"""
    
    # ✅ FIX: Assign default value di level fungsi (sebelum _save())
    if last_seen is None:
        last_seen = datetime.datetime.now()
    
    def _save():
        with db_connection() as conn:
            cursor = conn.cursor()
            
            cursor.execute('''
                INSERT OR REPLACE INTO agents 
                (agent_id, device, android_version, manufacturer, last_seen)
                VALUES (?, ?, ?, ?, ?)
            ''', (agent_id, device, android_version, manufacturer, last_seen))
            
            conn.commit()
            return cursor.rowcount
    
    return execute_with_retry(_save)

def get_agents(limit=100):
    """Get all agents with retry"""
    def _get():
        with db_connection() as conn:
            cursor = conn.cursor()
            cursor.execute('''
                SELECT agent_id, device, android_version, manufacturer, last_seen, created_at
                FROM agents ORDER BY last_seen DESC LIMIT ?
            ''', (limit,))
            rows = cursor.fetchall()
            
            agents_list = []
            for row in rows:
                agents_list.append({
                    'agent_id': row['agent_id'],
                    'device': row['device'],
                    'android_version': row['android_version'],
                    'manufacturer': row['manufacturer'],
                    'last_seen': row['last_seen'],
                    'created_at': row['created_at']
                })
            return agents_list
    
    return execute_with_retry(_get)

def get_agent(agent_id):
    """Get single agent with retry"""
    def _get():
        with db_connection() as conn:
            cursor = conn.cursor()
            cursor.execute('SELECT * FROM agents WHERE agent_id = ?', (agent_id,))
            row = cursor.fetchone()
            if row:
                return dict(row)
            return None
    
    return execute_with_retry(_get)

# ==================== COMMAND OPERATIONS ====================

def save_command(agent_id=None, command=None, status=None, cmd_id=None):
    """Save command with retry"""
    def _save():
        with db_connection() as conn:
            cursor = conn.cursor()
            
            if cmd_id:
                cursor.execute('UPDATE commands SET status = ?, sent_at = CURRENT_TIMESTAMP WHERE id = ?', 
                             (status, cmd_id))
                result = cmd_id
            else:
                created_at = datetime.datetime.now()
                cursor.execute('''
                    INSERT INTO commands (agent_id, command, status, created_at)
                    VALUES (?, ?, ?, ?)
                ''', (agent_id, command, status or 'pending', created_at))
                result = cursor.lastrowid
            
            conn.commit()
            return result
    
    return execute_with_retry(_save)

def get_commands(agent_id=None, status=None, limit=100):
    """Get commands with retry"""
    def _get():
        with db_connection() as conn:
            cursor = conn.cursor()
            query = 'SELECT id, agent_id, command, status, sent_at, created_at FROM commands WHERE 1=1'
            params = []
            
            if agent_id:
                query += ' AND agent_id = ?'
                params.append(agent_id)
            if status:
                query += ' AND status = ?'
                params.append(status)
            
            query += ' ORDER BY created_at DESC LIMIT ?'
            params.append(limit)
            
            cursor.execute(query, params)
            rows = cursor.fetchall()
            return [dict(row) for row in rows]
    
    return execute_with_retry(_get)

# ==================== RESULT OPERATIONS ====================

def save_result(agent_id, command, result, command_id=None, timestamp=None):
    """Save result with retry"""
    
    # ✅ FIX: Assign default value di level fungsi (sebelum _save())
    if timestamp is None:
        timestamp = datetime.datetime.now()
    
    def _save():
        with db_connection() as conn:
            cursor = conn.cursor()
            
            result_str = json.dumps(result) if isinstance(result, dict) else str(result)
            result_size = len(result_str)
            
            cursor.execute('''
                INSERT INTO results 
                (agent_id, command_id, command, result, result_size, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
            ''', (agent_id, command_id, command, result_str, result_size, timestamp))
            
            conn.commit()
            return cursor.lastrowid
    
    return execute_with_retry(_save)

def get_results(agent_id=None, command=None, limit=100):
    """Get results with retry"""
    def _get():
        with db_connection() as conn:
            cursor = conn.cursor()
            query = 'SELECT id, agent_id, command_id, command, result, result_size, created_at FROM results WHERE 1=1'
            params = []
            
            if agent_id:
                query += ' AND agent_id = ?'
                params.append(agent_id)
            if command:
                query += ' AND command = ?'
                params.append(command)
            
            query += ' ORDER BY created_at DESC LIMIT ?'
            params.append(limit)
            
            cursor.execute(query, params)
            rows = cursor.fetchall()
            
            results_list = []
            for row in rows:
                try:
                    result_data = json.loads(row['result']) if row['result'] else None
                except:
                    result_data = row['result']
                results_list.append({
                    'id': row['id'],
                    'agent_id': row['agent_id'],
                    'command_id': row['command_id'],
                    'command': row['command'],
                    'result': result_data,
                    'result_size': row['result_size'],
                    'created_at': row['created_at']
                })
            return results_list
    
    return execute_with_retry(_get)

def delete_old_results(days=30):
    """Delete old results with retry"""
    def _delete():
        with db_connection() as conn:
            cursor = conn.cursor()
            cutoff_date = datetime.datetime.now() - datetime.timedelta(days=days)
            cursor.execute('DELETE FROM results WHERE created_at < ?', (cutoff_date,))
            deleted = cursor.rowcount
            conn.commit()
            return deleted
    
    return execute_with_retry(_delete)

def get_stats():
    """Get statistics with retry"""
    def _get():
        with db_connection() as conn:
            cursor = conn.cursor()
            cursor.execute('SELECT COUNT(*) as count FROM agents')
            agent_count = cursor.fetchone()['count']
            cursor.execute('SELECT COUNT(*) as count FROM commands WHERE status = "pending"')
            pending_count = cursor.fetchone()['count']
            cursor.execute('SELECT COUNT(*) as count FROM results')
            result_count = cursor.fetchone()['count']
            return {'agents': agent_count, 'pending_commands': pending_count, 'results': result_count}
    
    return execute_with_retry(_get)

# ==================== LEGACY FUNCTIONS ====================

def get_connection_legacy():
    """Legacy connection for backward compatibility"""
    conn = sqlite3.connect(DATABASE, timeout=DB_TIMEOUT, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    return conn
